package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;
import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.Empty;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Status;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandIntake;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.common.command.RegionalWords;
import net.firedevops.firemud.entitymanagement.v1.ItemAnswer;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.SpeechPlan;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands.Placement;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Budget;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.region.RegionIntake.Input;
import net.firedevops.firemud.gamesession.region.RegionIntake.Kind;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerTestFixtures;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import net.firedevops.firemud.gamesession.v1.TickNoticePayload;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.SQLDialect;
import org.jooq.TransactionContext;
import org.jooq.TransactionListener;
import org.jooq.TransactionProvider;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.PGConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class RegionCommandPostgresIntegrationTest {
  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private static final HikariDataSource POOL = new HikariDataSource();
  private static final Budget BUDGET = new Budget(200, 200, 20, 20, 2);
  private static final AtomicInteger SQL = new AtomicInteger();
  private static final AtomicInteger TRANSACTIONS = new AtomicInteger();
  private static final CommandHistory.Clearance NO_HOLDS = (tx, start, end) -> true;
  private static final String TOKEN = "a".repeat(64);
  private static DSLContext db;
  private static CommandHistory history;
  private static final RegionOwner OWNER = SEVEN.toBuilder().setOwnerCount(1).build();
  private PostgresRegionCommands store;

  private PostgresRegionCommands connect() {
    return new PostgresRegionCommands(
        db, "commands", () -> List.of(target(OWNER)), Duration.ofSeconds(5));
  }

  @BeforeAll
  static void migrate() {
    POOL.setJdbcUrl(
        POSTGRES.getJdbcUrl()
            + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
            + "currentSchema=region_commands");
    POOL.setUsername(POSTGRES.getUsername());
    POOL.setPassword(POSTGRES.getPassword());
    POOL.setMaximumPoolSize(10);
    CanonicalGameplayIssuerTestFixtures.migrateSchema(
        POOL,
        "region_commands",
        "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath(),
        null);
    db = DSL.using(POOL, SQLDialect.POSTGRES);
    db.configuration().set(ExecuteListener.onExecuteStart(c -> SQL.incrementAndGet()));
    db.configuration().set(TransactionListener.onBeginStart(c -> TRANSACTIONS.incrementAndGet()));
    // Report a deadlock well before a lock timeout could hide it.
    db.execute("alter system set deadlock_timeout='50ms'");
    db.fetch("select pg_reload_conf()");
    history = new CommandHistory(db, Duration.ofSeconds(5));
    history.prepare();
  }

  @AfterAll
  static void afterAll() {
    POOL.close();
  }

  private static Target target(RegionOwner owner) {
    return new Target(owner.getRegion(), owner.getRegionEpoch(), Optional.empty(), 250);
  }

  private void activate(RegionOwner owner) {
    store.install(target(owner), owner, TOKEN);
    assertThat(store.activate(owner, Map.of())).isTrue();
  }

  @BeforeEach
  void reset() {
    db.execute(
        """
        truncate gs_command_session,gs_command_actor,gs_region_command,gs_command_batch,gs_command_region,
        gs_tick_notice,gs_command_history
        """);
    db.execute(
        "update gs_command_cutoff set restore_pending=false,refuse_before=now()-interval '2"
            + " hours',keep_for=interval '2 hours',result_keep_for=interval '2 hours'");
    store = connect();
    activate(OWNER);
  }

  private static String id(long time) {
    var random = UUID.randomUUID();
    return new UUID(
            time << 16 | 0x7000 | (random.getMostSignificantBits() & 0xfff),
            random.getLeastSignificantBits())
        .toString();
  }

  private static String uuid() {
    return UUID.randomUUID().toString();
  }

  private static ForwardedCommand next(ForwardedCommand command, long sequence) {
    return command.toBuilder()
        .setSessionSequence(sequence)
        .setCommandId(id(System.currentTimeMillis()))
        .build();
  }

  private static Address address(ForwardedCommand c) {
    return new Address(
        c.getExpectedOwner().getRegion(),
        "holder",
        CommandHolder.newBuilder()
            .setSessionId(c.getPlayer().getSessionId())
            .setBindingGeneration(c.getBindingGeneration())
            .setFrontEndGeneration(c.getFrontEndGeneration())
            .build());
  }

  private PostgresRegionCommands.Resume open(ForwardedCommand c, int capacity) {
    var p = c.getPlayer();
    return store.open(
        c.getExpectedOwner(),
        address(c),
        p.getPlayableStateNamespaceId(),
        p.getCharacterId(),
        p.getAccountId(),
        capacity);
  }

  private ForwardedCommand player(RegionOwner owner, int capacity) {
    return player(owner, capacity, true);
  }

  private ForwardedCommand player(RegionOwner owner, int capacity, boolean open) {
    var player =
        FIRST.getPlayer().toBuilder()
            .setAccountId(uuid())
            .setCharacterId(uuid())
            .setSessionId(uuid());
    var c = next(FIRST, 1).toBuilder().setExpectedOwner(owner).setPlayer(player).build();
    if (open) open(c, capacity);
    return c;
  }

  private static Input step(ForwardedCommand c) {
    return Input.move(c, 1000);
  }

  private RegionIntake.Reply save(ForwardedCommand c) {
    return store.save(List.of(step(c))).getFirst().orElseThrow();
  }

  private static CommandTurn turn(RegionOwner owner, long tick) {
    return CommandTurn.newBuilder().setOwner(owner).setTickId(tick).build();
  }

  private PlanMovesRequest pick(RegionOwner owner, long tick) {
    var t = turn(owner, tick);
    return store.pickOrAdvance(List.of(t), BUDGET).get(t);
  }

  private static PlanMovesResponse plan(PlanMovesRequest pick, boolean refuse) {
    var b = PlanMovesResponse.newBuilder().setTurn(pick.getTurn());
    for (var m : pick.getMovesList()) b.addPlans((refuse ? WALL : ROUTE).toBuilder().setMove(m));
    return b.build();
  }

  private Sealed seal(PlanMovesRequest pick, boolean refuse) {
    return store.seal(pick, plan(pick, refuse)).orElseThrow();
  }

  private static Optional<MoveBatchAnswers> answers(Sealed batch) {
    return batch
        .world()
        .map(w -> {
          var a = MoveBatchAnswers.newBuilder().setDigest(w.getDigest()).setBatchId(w.getBatchId());
          for (var member : w.getMembersList())
            a.addAnswers(
                MoveAnswer.newBuilder()
                    .setCommandId(member.getMove().getCommandId())
                    .setOrdinal(member.getOrdinal())
                    .setEffectId(member.getEffectId())
                    .setAppliedVersion(member.getRoute().getFromLocationVersion() + 1));
          return a.build();
        });
  }

  private int scalar(String sql) {
    return db.fetchSingle(sql).get(0, Integer.class);
  }

  // Count transaction setup too. Limits allow small changes but reject extra trips per player.
  private record MoveWork(int save, int pick, int seal, int finish) {
    MoveWork {
      assertThat(save).as("save statements").isBetween(1, 16);
      assertThat(pick).as("pick statements").isBetween(1, 6);
      assertThat(seal).as("seal statements").isBetween(1, 12);
      assertThat(finish).as("finish statements").isBetween(1, 16);
    }
  }

  private MoveWork counts(int n, long tick) {
    var inputs = IntStream.range(0, n).mapToObj(i -> step(player(OWNER, 1))).toList();
    SQL.set(0);
    assertThat(store.save(inputs)).allMatch(r -> r.orElseThrow().decision() == Admission.ACCEPT);
    int intake = SQL.getAndSet(0);
    var request = pick(OWNER, tick);
    assertThat(request.getMovesCount()).isEqualTo(n);
    int picking = SQL.getAndSet(0);
    var batch = seal(request, false);
    int sealing = SQL.getAndSet(0);
    assertThat(store.finish(OWNER, batch, answers(batch))).hasSize(n);
    var work = new MoveWork(intake, picking, sealing, SQL.get());
    assertThat(store.pending(10)).hasSize(1);
    var notice = store.pending(1).iterator().next();
    assertThat(notice.results()).hasSize(n).allMatch(r -> r.room().orElseThrow() == 102);
    store.acknowledgeNotices(List.of(notice.id()));
    return work;
  }

  @Test
  void sameStatementsForOneAndFiftyWithIdleAndRestartBetweenBatches() {
    var one = counts(1, 0);
    store = connect();
    assertThat(pick(OWNER, 1).getMovesList()).isEmpty();
    store = connect();
    assertThat(pick(OWNER, 1).getMovesList()).isEmpty();
    assertThat(pick(OWNER, 2).getMovesList()).isEmpty();
    store = connect();
    assertThat(counts(50, 3)).isEqualTo(one);
    assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(51);
    assertThat(scalar("select last_batch_tick from gs_command_region")).isEqualTo(3);
  }

  @Test
  void statusKeepsTheBoundResultWhenTheDatabaseClockMovesBack() {
    // Admit with a wider allowance, then read with the normal one to simulate clock rollback.
    var earlier =
        new PostgresRegionCommands(
            db, "commands", () -> List.of(target(OWNER)), Duration.ofMinutes(10));
    long future = System.currentTimeMillis() + Duration.ofMinutes(5).toMillis();
    var c = player(OWNER, 1).toBuilder().setCommandId(id(future)).build();
    var input = step(c);
    var refused = new RegionIntake.Status(Optional.empty(), "REFUSED_ID");
    assertThat(store.status(input)).isEqualTo(refused);
    var saved = earlier.save(List.of(input)).getFirst().orElseThrow();
    assertThat(saved.decision()).isEqualTo(Admission.ACCEPT);
    assertThat(store.status(input).stored().orElseThrow().state()).isEqualTo(State.WAITING);
    var batch = seal(pick(OWNER, 0), false);
    assertThat(store.status(input).stored().orElseThrow().state()).isEqualTo(State.IN_BATCH);
    var result = store.finish(OWNER, batch, answers(batch)).getFirst();
    assertThat(result.state()).isEqualTo(State.APPLIED);
    var expected = earlier.status(input).stored().orElseThrow();
    assertThat(expected.state()).isEqualTo(State.APPLIED);
    assertThat(expected.version()).isEqualTo(result.appliedVersion());
    assertThat(store.status(input).stored()).contains(expected);
    assertThat(save(c).stored()).contains(expected);

    var east = RegionIntake.normalize("EAST");
    var other = REGION.toBuilder().setGameInstanceId(uuid()).build();
    for (var invalid :
        List.of(
            c.toBuilder()
                .setExpectedOwner(OWNER.toBuilder().setRegion(other))
                .setPlayer(c.getPlayer().toBuilder().setGameInstanceId(other.getGameInstanceId()))
                .build(),
            c.toBuilder().setPlayer(c.getPlayer().toBuilder().setAccountId(uuid())).build(),
            c.toBuilder().setPlayer(c.getPlayer().toBuilder().setCharacterId(uuid())).build(),
            c.toBuilder().setNormalizedRequest(east).build(),
            c.toBuilder()
                .setNormalizedRequest(east)
                .setContentFingerprint(CommandIntake.fingerprint(east))
                .build(),
            c.toBuilder().setCommandId(id(future)).build(),
            c.toBuilder().setCommandId(uuid()).build())) {
      assertThat(store.status(step(invalid))).isEqualTo(refused);
    }
    assertThat(store.status(input).stored()).contains(expected);
    assertThat(scalar("select count(*) from gs_command_history")).isOne();
  }

  @ParameterizedTest
  @CsvSource({"1000,2000,0,4", "2000,1000,0,8", "1001,0,0,5", "0,1000,0,1", "1000,2000,9,9"})
  void successfulPlanPacesStepsOnBothSidesOfFinish(
      long plannedDelay, long incomingDelay, long due, int expected) {
    var before = player(OWNER, 2);
    var after = player(OWNER, 2);
    save(before);
    save(after);
    var picked = pick(OWNER, 0);
    var planned = plan(picked, false).toBuilder();
    for (var move : planned.getPlansBuilderList()) move.setStepDelayMs(plannedDelay);
    var batch = store.seal(picked, planned.build()).orElseThrow();
    var queued = new Input(next(before, 2), Kind.STEP, null, 0, 1, due, incomingDelay);
    var later = new Input(next(after, 2), Kind.STEP, null, 0, 1, due, incomingDelay);
    assertThat(store.save(List.of(queued)).getFirst().orElseThrow().decision())
        .isEqualTo(Admission.ACCEPT);
    store.finish(OWNER, batch, answers(batch));
    store = connect();
    assertThat(store.save(List.of(later)).getFirst().orElseThrow().decision())
        .isEqualTo(Admission.ACCEPT);
    for (var command : List.of(queued, later))
      assertThat(store.status(command).stored().orElseThrow().firstTick()).isEqualTo(expected);
    for (int tick = 1; tick < expected; tick++)
      assertThat(pick(OWNER, tick).getMovesList()).isEmpty();
    assertThat(pick(OWNER, expected).getMovesCount()).isEqualTo(2);
  }

  @Test
  void actorPaceSurvivesAnEmptyQueueTransferAndFailedStep() {
    var c = player(OWNER, 1);
    save(c);
    var batch = seal(pick(OWNER, 0), false);
    store.finish(OWNER, batch, answers(batch));
    store.closeForTransfer(OWNER, address(c));
    var successor =
        next(c, 1).toBuilder()
            .setBindingGeneration("2")
            .setFrontEndGeneration(2)
            .setPlayer(c.getPlayer().toBuilder().setSessionId(uuid()))
            .build();
    open(successor, 1);
    var step = Input.move(successor, 0);
    store.save(List.of(step));
    assertThat(store.status(step).stored().orElseThrow().firstTick()).isEqualTo(4);
    for (int tick = 1; tick < 4; tick++) assertThat(pick(OWNER, tick).getMovesList()).isEmpty();
    var refused = seal(pick(OWNER, 4), true);
    store.finish(OWNER, refused, Optional.empty());
    assertThat(scalar("select last_step_tick from gs_command_actor")).isZero();
    assertThat(scalar("select next_step_tick from gs_command_actor")).isEqualTo(4);
  }

  @Test
  void slotRacesAndLostRepliesCannotOverbookOrLeakResults() throws Exception {
    var c = player(OWNER, 1);
    var second = next(c, 2);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = new CountDownLatch(1);
      var saves =
          List.of(c, second).stream()
              .map(command ->
                  workers.submit(() -> {
                    start.await();
                    return save(command).decision();
                  }))
              .toList();
      start.countDown();
      assertThat(saves.getFirst().get()).isEqualTo(Admission.ACCEPT);
      assertThat(saves.getLast().get()).isIn(Admission.GAP, Admission.NO_PLACE);
    }
    assertThat(
            scalar(
                "select (select count(*) from gs_command_history)+(select count(*) from"
                    + " gs_region_command)"))
        .isOne();
    assertThat(save(c).stored().orElseThrow().state()).isIn(State.WAITING, State.NOT_APPLIED);
    var changed = RegionIntake.normalize("EAST");
    assertThat(
            save(c.toBuilder()
                    .setNormalizedRequest(changed)
                    .setContentFingerprint(CommandIntake.fingerprint(changed))
                    .build())
                .stored())
        .isEmpty();
    assertThat(save(second).decision()).isIn(Admission.REPEATED, Admission.NO_PLACE);
    assertThat(save(second).reason()).isEqualTo("REFUSED_NEVER_SAVED");
  }

  @Test
  void concurrentActorsCannotClaimOneIdAcrossWorkingAndHistory() throws Exception {
    var first = player(OWNER, 1);
    var other = player(OWNER, 1).toBuilder().setCommandId(first.getCommandId()).build();
    var replacement = next(first, 2).toBuilder().setPathNumber(2).build();
    var group =
        List.of(
            new Input(first, Kind.STEP, "walk", 0, 1, 0, 1000),
            new Input(replacement, Kind.STEP, "walk", 0, 1, 0, 1000));
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = new CountDownLatch(1);
      var replacing =
          threads.submit(() -> {
            start.await();
            return store.save(group);
          });
      var competing =
          threads.submit(() -> {
            start.await();
            return save(other);
          });
      start.countDown();
      var replies = replacing.get();
      assertThat(replies.getLast().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
      assertThat(List.of(replies.getFirst().orElseThrow().decision(), competing.get().decision()))
          .containsExactlyInAnyOrder(Admission.ACCEPT, Admission.REFUSED_ID);
    }
    assertThat(
            scalar(
                "select (select count(*) from gs_region_command)+(select count(*) from"
                    + " gs_command_history)"))
        .isEqualTo(2);
    assertThat(List.of(store.status(step(first)), store.status(step(other))))
        .filteredOn(s -> s.stored().isPresent())
        .hasSize(1);
  }

  @Test
  void replacementAndRefusedStepBackShareTheHoldersAnswer() {
    var first = player(OWNER, 1);
    var replacement = next(first, 2);
    var back = next(first, 3).toBuilder().setPathNumber(2).setCommandId(id(1234567)).build();
    var replies =
        store.save(
            List.of(
                new Input(first, Kind.STEP, "walk", 0, 1, 0, 1000),
                new Input(replacement, Kind.STEP, "walk", 0, 1, 0, 1000),
                new Input(back, Kind.STEP_BACK, null, 0, 1, 0, 0)));
    assertThat(replies.getLast().orElseThrow().decision()).isEqualTo(Admission.REFUSED_ID);
    var replaced = store.status(step(first)).stored().orElseThrow();
    assertThat(replaced.state()).isEqualTo(State.NOT_APPLIED);
    assertThat(replaced.reason()).isEqualTo("REPLACED");
    assertThat(scalar("select places_used from gs_command_session")).isOne();
    var notice = store.pending(10).iterator().next();
    assertThat(notice.results()).hasSize(1);
    assertThat(notice.results().getFirst().commandId()).isEqualTo(first.getCommandId());
    assertThat(notice.results().getFirst().brokenPath()).contains(2L);
    assertThat(pick(OWNER, 0).getMoves(0).getCommandId()).isEqualTo(replacement.getCommandId());
  }

  @Test
  void sealedMoveKeepsItsPlaceAndOnlySequenceReplayProvesTheRefusal() {
    var first = player(OWNER, 1);
    var second = next(first, 2);
    store.save(List.of(new Input(first, Kind.STEP, "walk", 0, 1, 0, 1000)));
    var batch = seal(pick(OWNER, 0), false);
    var group = List.of(new Input(second, Kind.STEP, "walk", 0, 1, 0, 1000));
    assertThat(store.save(group).getFirst().orElseThrow().decision()).isEqualTo(Admission.NO_PLACE);
    assertThat(store.status(step(first)).stored().orElseThrow().state()).isEqualTo(State.IN_BATCH);
    assertThat(store.status(step(second)).reason()).isEqualTo("UNKNOWN");
    var replay = store.save(group).getFirst().orElseThrow();
    assertThat(replay.decision()).isEqualTo(Admission.REPEATED);
    assertThat(replay.reason()).isEqualTo("REFUSED_NEVER_SAVED");
    assertThat(store.finish(OWNER, batch, answers(batch)).getFirst().state())
        .isEqualTo(State.APPLIED);
    assertThat(scalar("select places_used from gs_command_session")).isZero();
  }

  @Test
  void typedHeadWaitsAcrossHigherPriorityWorkAndMixedPlansRecoverInOrder() {
    var first = player(OWNER, 2);
    var later = next(first, 2);
    var other = player(OWNER, 1);
    store.save(
        List.of(
            new Input(first, Kind.STEP, null, 10, 1, 1, 1000),
            new Input(later, Kind.PLACE, null, -1, 1, 0, 0),
            new Input(other, Kind.STEP, null, 0, 1, 1, 1000)));
    assertThat(pick(OWNER, 0).getMovesCount()).isZero();
    var pick = pick(OWNER, 1);
    assertThat(pick.getMovesCount()).isEqualTo(2);
    assertThat(pick.getMovesList()).noneMatch(m -> m.getCommandId().equals(later.getCommandId()));
    var planned =
        plan(pick, false).toBuilder()
            .setPlans(0, WALL.toBuilder().setMove(pick.getMoves(0)))
            .build();
    var sealed = store.seal(pick, planned).orElseThrow();
    assertThat(sealed.world().orElseThrow().getMembers(0).getOrdinal()).isOne();
    var results = connect().finish(OWNER, sealed, answers(sealed));
    assertThat(results.getFirst().state()).isEqualTo(State.REFUSED);
    assertThat(results.getLast().state()).isEqualTo(State.APPLIED);
    assertThat(connect().finish(OWNER, sealed, Optional.empty())).isEqualTo(results);
  }

  @Test
  void batchCancellationTransferAndOriginalAddressSurviveAmbiguousFinish() {
    var c = player(OWNER, 3);
    var grouped = new Input(c, Kind.STEP, "walk", 0, 1, 0, 1000);
    store.save(List.of(grouped));
    var old = pick(OWNER, 0);
    var replacement = next(c, 2);
    store.save(List.of(new Input(replacement, Kind.STEP, "walk", 0, 1, 0, 1000)));
    assertThat(store.seal(old, plan(old, false))).isEmpty();
    var batch = seal(pick(OWNER, 0), false);
    store.closeForTransfer(OWNER, address(c));
    assertThat(save(next(c, 3)).decision()).isEqualTo(Admission.STALE_BINDING);
    assertThat(open(c, 3).lastSettledSequence()).isEqualTo(2);
    store.closeForTransfer(OWNER, address(c));
    var successor =
        c.toBuilder()
            .setBindingGeneration("2")
            .setFrontEndGeneration(2)
            .setPlayer(c.getPlayer().toBuilder().setSessionId(uuid()))
            .build();
    assertThat(open(successor, 3).lastSettledSequence()).isZero();
    store.end(address(c), EndReason.LOGOUT);
    var result = store.finish(OWNER, batch, answers(batch));
    assertThat(result.getFirst().state()).isEqualTo(State.APPLIED);
    assertThat(store.pending(20))
        .hasSize(2)
        .allMatch(n -> n.results().getFirst().address().orElseThrow().equals(address(c)));
    var fresh = player(OWNER, 1);
    save(fresh);
    var later = seal(pick(OWNER, 1), true);
    assertThat(connect().finish(OWNER, batch, Optional.empty())).isEqualTo(result);
    assertThat(store.pending(20)).hasSize(2);
    assertThat(store.finish(OWNER, later, Optional.empty()).getFirst().state())
        .isEqualTo(State.REFUSED);
    assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(3);
  }

  @Test
  void lostOpenReplyCanDrainAndReopenOnTheSameFrontEnd() {
    var first = player(OWNER, 2, false);
    var pending = address(first);
    // Ignore the reply. The socket holds only the address it recorded before opening.
    open(first, 2);
    var fresh =
        next(first, 1).toBuilder()
            .setBindingGeneration("2")
            .setPlayer(first.getPlayer().toBuilder().setSessionId(uuid()))
            .build();
    assertThatThrownBy(() -> open(fresh, 2)).isInstanceOf(IllegalStateException.class);
    store.end(pending, EndReason.DISCONNECTED);
    assertThat(store.drained()).containsExactly(pending);
    store.acknowledgeTeardown(pending);
    open(fresh, 2);
    store.end(pending, EndReason.LOGOUT);
    assertThat(store.drained()).isEmpty();
    save(fresh);
    assertThat(pick(OWNER, 0).getMoves(0).getCommandId()).isEqualTo(fresh.getCommandId());
  }

  @Test
  void transferRejectsAnEndedBindingBeforeAndAfterTeardown() {
    var command = player(OWNER, 1);
    var address = address(command);
    save(command);
    var batch = seal(pick(OWNER, 0), false);
    store.end(address, EndReason.LOGOUT);
    assertThatThrownBy(() -> store.closeForTransfer(OWNER, address))
        .isInstanceOf(IllegalStateException.class);
    assertThat(store.drained()).isEmpty();
    store.finish(OWNER, batch, answers(batch));
    assertThat(store.drained()).containsExactly(address);
    store.acknowledgeTeardown(address);
    assertThatThrownBy(() -> store.closeForTransfer(OWNER, address))
        .isInstanceOf(IllegalStateException.class);
    assertThat(store.drained()).isEmpty();
  }

  @Test
  void accountEndDropsWaitingWorkButKeepsTheSealedMoveUntilSettlement() {
    var first = player(OWNER, 2);
    save(first);
    save(next(first, 2));
    var batch = seal(pick(OWNER, 0), false);
    var binding = address(first);
    store.end(binding, EndReason.ENDED_BY_ACCOUNT);
    assertThat(store.drained()).isEmpty();
    assertThat(scalar("select count(*) from gs_region_command where state='WAITING'")).isZero();
    assertThat(
            scalar(
                "select count(*) from gs_command_history where state='NOT_APPLIED' and reason='ENDED_BY_ACCOUNT'"))
        .isOne();
    assertThat(store.finish(OWNER, batch, answers(batch)).getFirst().state())
        .isEqualTo(State.APPLIED);
    assertThat(connect().drained()).containsExactly(binding);
    assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(2);
  }

  @Test
  void logoutRecoveryCancelsWaitingMovesSpeechAndItemsButSettlesTheSealedTick() {
    var leaving = player(OWNER, 4);
    var walker = player(OWNER, 4);
    var speaker = player(OWNER, 4);
    place(leaving, "Ash", 101, 5);
    place(walker, "Bryn", 101, 5);
    place(speaker, "Cleo", 101, 5);
    store.entityReady(OWNER);
    store.save(List.of(action(leaving, GET_LAMP.getAction()), step(walker), say(speaker)));
    var pick = pick(OWNER, 0);
    var sealed = store.seal(pick, mixed(pick)).orElseThrow();
    var saved =
        store.save(
            List.of(
                step(next(leaving, 2)),
                say(next(leaving, 3)),
                action(next(leaving, 4), GET_LAMP.getAction())));
    assertThat(saved).allMatch(reply -> reply.orElseThrow().decision() == Admission.ACCEPT);

    var binding = address(leaving);
    assertThatThrownBy(() -> brokenCommit(true).end(binding, EndReason.ENDED_BY_ACCOUNT))
        .isInstanceOf(RuntimeException.class);
    var recovery = connect();
    assertThat(recovery.unfinishedEnds()).containsExactly(binding);
    assertThat(recovery.drained()).isEmpty();
    recovery.settleEnd(binding);
    assertThat(scalar("select count(*) from gs_region_command where state='WAITING'")).isZero();
    assertThat(
            scalar(
                "select count(*) from gs_command_history where state='NOT_APPLIED'"
                    + " and reason='ENDED_BY_ACCOUNT'"))
        .isEqualTo(3);
    assertThat(recovery.drained()).isEmpty();
    assertThat(scalar("select count(*) from gs_tick_notice where tick_id is null")).isOne();

    var writer = installNext(recovery, sealed);
    var items = itemAnswers(sealed);
    var outcomes = recovery.finishItems(writer, sealed, answers(sealed), items);
    assertThat(outcomes).hasSize(3).allMatch(o -> o.state() == State.APPLIED);
    assertThat(connect().finishItems(writer, sealed, answers(sealed), items)).isEqualTo(outcomes);
    assertThat(recovery.drained()).containsExactly(binding);
    assertThat(recovery.unfinishedEnds()).isEmpty();
    assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(6);
    assertThat(scalar("select count(*) from gs_tick_notice where tick_id=0")).isOne();
    assertThat(scalar("select count(*) from gs_tick_notice")).isEqualTo(2);
  }

  @Test
  void aNewWorkerSettlesAnAcceptedAccountEndEvenIfTheCallerNeverReturns() {
    var c = player(OWNER, 1);
    save(c);
    var planned = pick(OWNER, 0);
    var original = address(c);
    // Losing the first commit leaves the move waiting. A live retry can still record the
    // independent Account end after a disconnect, even if that retry loses its reply.
    var refused = brokenCommit(false);
    assertThatThrownBy(() -> refused.end(original, EndReason.ENDED_BY_ACCOUNT))
        .isInstanceOf(RuntimeException.class);
    assertThat(connect().unfinishedEnds()).isEmpty();
    connect().end(original, EndReason.DISCONNECTED);
    var interrupted = brokenCommit(true);
    assertThatThrownBy(() -> interrupted.end(original, EndReason.ENDED_BY_ACCOUNT))
        .isInstanceOf(RuntimeException.class);
    // The old worker stopped before archiving. Even a plan already at SEAL cannot apply.
    var resumed = connect();
    assertThat(resumed.seal(planned, plan(planned, false))).isEmpty();
    assertThat(resumed.drained()).isEmpty();
    assertThat(resumed.unfinishedEnds()).containsExactly(original);
    resumed.unfinishedEnds().forEach(resumed::settleEnd);
    assertThat(connect().drained()).containsExactly(original);
    connect().settleEnd(original);
    assertThat(scalar("select count(*) from gs_command_history where reason='ENDED_BY_ACCOUNT'"))
        .isOne();
    assertThat(connect().unfinishedEnds()).isEmpty();
    resumed.acknowledgeTeardown(original);
    var fresh =
        next(c, 1).toBuilder()
            .setBindingGeneration("2")
            .setPlayer(c.getPlayer().toBuilder().setSessionId(uuid()))
            .build();
    open(fresh, 1);
    save(fresh);
    connect().settleEnd(original);
    assertThat(scalar("select count(*) from gs_region_command where state='WAITING'")).isOne();
    assertThat(connect().drained()).isEmpty();
  }

  @Test
  void sessionEndRacingSealWinsOnceAndTeardownSurvivesRestart() throws Exception {
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 5; i++) {
        var c = player(OWNER, 1);
        save(c);
        int tick = scalar("select last_tick+1 from gs_command_region");
        var pick = pick(OWNER, tick);
        var latch = new CountDownLatch(1);
        var ending =
            threads.submit(() -> {
              latch.await();
              store.end(address(c), EndReason.LOGOUT);
              return true;
            });
        var sealing =
            threads.submit(() -> {
              latch.await();
              return store.seal(pick, plan(pick, false));
            });
        latch.countDown();
        ending.get();
        var sealed = sealing.get();
        if (sealed.isPresent()) {
          assertThat(store.drained()).isEmpty();
          store.finish(OWNER, sealed.get(), answers(sealed.get()));
        }
        assertThat(connect().drained()).containsExactly(address(c));
        assertThatThrownBy(() -> open(c, 1)).isInstanceOf(IllegalStateException.class);
        store.acknowledgeTeardown(address(c));
        store.acknowledgeTeardown(address(c));
        assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(i + 1);
      }
    }
  }

  @Test
  void retryAgeSurvivesRestartWithTheManifestOpenAndNoCommandResult() {
    save(player(OWNER, 3));
    var batch = seal(pick(OWNER, 0), false);
    assertThat(
            db.fetchSingle("select attempts=1 and last_attempt_at=sealed_at from gs_command_batch")
                .get(0, Boolean.class))
        .isTrue();
    db.execute(
        """
        update gs_command_batch set sealed_at=statement_timestamp()-interval '24 hours',
          attempts=41,last_attempt_at=statement_timestamp()-interval '5 seconds'
        """);
    var original = preservedBatch();
    var restarted = connect();
    var successor = EIGHT.toBuilder().setOwnerCount(2).build();
    var target = restarted.targets().iterator().next();
    assertThat(restarted.install(target, successor, "b".repeat(64)).open()).contains(batch);
    assertThatThrownBy(() -> store.reserveRetry(OWNER, batch.id()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> restarted.reserveRetry(successor, UUID.randomUUID().toString()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(restarted.reserveRetry(successor, batch.id()))
        .isEqualTo(new RegionCommands.Retry(41, 0, true));
    assertThat(preservedBatch()).isEqualTo(original);
    assertThat(retryState()).isEqualTo("EXHAUSTED");
    assertThat(
            db.fetchSingle(
                    """
                    select state='STALLED' and last_tick=-1 and open_batch_id=?::uuid from gs_command_region
                    """,
                    batch.id())
                .get(0, Boolean.class))
        .isTrue();
    assertThat(db.fetchSingle("select state from gs_region_command").get(0, String.class))
        .isEqualTo("IN_BATCH");
    assertThat(db.fetchCount(DSL.table("gs_command_history"))).isZero();
    assertThat(db.fetchCount(DSL.table("gs_tick_notice"))).isZero();
    assertThat(connect().targets()).isEmpty();
  }

  private static String preservedBatch() {
    return db.fetchSingle(
            "select (to_jsonb(b)-'retry_state'-'attempts')::text from gs_command_batch b")
        .get(0, String.class);
  }

  private static String retryState() {
    return db.fetchSingle("select retry_state from gs_command_batch").get(0, String.class);
  }

  private static void authorizeOnce(String id) {
    // Disposable test cluster only. Production grants belong to the database operator.
    if (db.fetchOne("select 1 from pg_roles where rolname='firemud_command_operator'") == null)
      db.execute("create role firemud_command_operator nologin");
    db.execute("grant usage on schema region_commands to firemud_command_operator");
    db.execute("grant select,update (state) on gs_command_region to firemud_command_operator");
    db.execute("grant select,update (retry_state) on gs_command_batch to firemud_command_operator");
    db.transaction(configuration -> {
      var tx = configuration.dsl();
      tx.execute("set local role firemud_command_operator");
      tx.fetchSingle(
          """
          select 1 from gs_command_region
           where state='STALLED' and open_batch_id=?::uuid for update
          """,
          id);
      assertThat(
              tx.execute(
                  """
                  update gs_command_batch set retry_state='MANUAL'
                   where batch_id=?::uuid and finished_at is null
                  """,
                  id))
          .isOne();
      assertThat(
              tx.execute(
                  """
                  update gs_command_region set state='SETTLING'
                   where open_batch_id=?::uuid and state='STALLED'
                  """,
                  id))
          .isOne();
    });
  }

  private RegionOwner installNext(PostgresRegionCommands recovery, Sealed batch) {
    var target = recovery.targets().iterator().next();
    var prior = target.prior().orElseThrow();
    var writer =
        prior.toBuilder()
            .setOwnerCount(prior.getOwnerCount() + 1)
            .setExecutorFence(UUID.randomUUID().toString())
            .build();
    assertThat(recovery.install(target, writer, TOKEN).open()).contains(batch);
    return writer;
  }

  @Test
  void onlyOneManualSettlementSurvivesCompetingOwnersAndACrash() {
    save(player(OWNER, 3));
    var batch = seal(pick(OWNER, 0), false);
    db.execute("update gs_command_batch set attempts=17284");
    var original = preservedBatch();
    assertThat(store.reserveRetry(OWNER, batch.id()).stalled()).isTrue();
    assertThatThrownBy(() -> db.execute("update gs_command_batch set retry_state='MANUAL'"))
        .isInstanceOf(DataAccessException.class);
    authorizeOnce(batch.id());
    var first = connect();
    var lost = installNext(first, batch);
    var second = connect();
    var winner = installNext(second, batch);
    assertThatThrownBy(() -> first.reserveRetry(lost, batch.id()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(second.reserveRetry(winner, batch.id()))
        .isEqualTo(new RegionCommands.Retry(17_285, 0, false));
    assertThat(retryState()).isEqualTo("SENT");
    assertThat(preservedBatch()).isEqualTo(original);
    // Even if the authorized worker died before making the call, this grant was spent.
    var restarted = connect();
    var replacement = installNext(restarted, batch);
    assertThat(restarted.reserveRetry(replacement, batch.id()))
        .isEqualTo(new RegionCommands.Retry(17_285, 0, true));
    assertThat(retryState()).isEqualTo("EXHAUSTED");
    assertThat(preservedBatch()).isEqualTo(original);
    assertThat(restarted.targets()).isEmpty();
    assertThat(db.fetchCount(DSL.table("gs_tick_notice"))).isZero();
    authorizeOnce(batch.id());
    var finalOwner = installNext(restarted, batch);
    assertThat(restarted.reserveRetry(finalOwner, batch.id()).attempts()).isEqualTo(17_286);
    restarted.finish(finalOwner, batch, answers(batch));
    assertThat(db.fetchCount(DSL.table("gs_command_history"))).isOne();
    assertThat(db.fetchCount(DSL.table("gs_tick_notice"))).isOne();
  }

  @Test
  void contradictoryAnswerCannotBeRearmedEvenWhenTheBatchHasAged() {
    save(player(OWNER, 3));
    var batch = seal(pick(OWNER, 0), false);
    db.execute("update gs_command_batch set sealed_at=now()-interval '25 hours'");
    store.stall(OWNER, "unproven apply");
    assertThat(retryState()).isEqualTo("CONFLICT");
    assertThatThrownBy(() -> authorizeOnce(batch.id())).isInstanceOf(DataAccessException.class);
    assertThat(retryState()).isEqualTo("CONFLICT");
    assertThat(store.targets()).isEmpty();
  }

  @Test
  void restartCannotShortenBackoffOrReplenishTheLastAttempt() {
    save(player(OWNER, 3));
    var batch = seal(pick(OWNER, 0), false);
    db.execute(
        """
        update gs_command_batch set attempts=17282, last_attempt_at=statement_timestamp()
        """);
    var restarted = connect();
    var pause = restarted.reserveRetry(OWNER, batch.id());
    assertThat(pause.waitMs()).isBetween(1L, 5000L);
    assertThat(pause.attempts()).isEqualTo(17_282);
    db.execute(
        "update gs_command_batch set attempts=17283,last_attempt_at=statement_timestamp()-interval"
            + " '6 seconds'");
    assertThat(restarted.reserveRetry(OWNER, batch.id()))
        .isEqualTo(new RegionCommands.Retry(17_284, 0, false));
    assertThat(connect().reserveRetry(OWNER, batch.id()))
        .isEqualTo(new RegionCommands.Retry(17_284, 0, true));
    assertThat(connect().targets()).isEmpty();
  }

  @Test
  void pausedOwnerCannotSealOrFinishAndSuccessorRecoversExactBytes() {
    var c = player(OWNER, 3);
    save(c);
    save(next(c, 2));
    var pick = pick(OWNER, 0);
    var batch = seal(pick, false);
    var next = EIGHT.toBuilder().setOwnerCount(2).build();
    var target = store.targets().iterator().next();
    var recovery = connect();
    var install = recovery.install(target, next, "b".repeat(64));
    assertThat(install.open()).contains(batch);
    assertThat(recovery.install(target, next, "b".repeat(64))).isEqualTo(install);
    assertThatThrownBy(() -> store.seal(pick, plan(pick, false)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> store.finish(OWNER, batch, answers(batch)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(save(next(c, 3)).decision()).isEqualTo(Admission.NOT_OWNER);
    recovery.finish(next, batch, answers(batch));
    assertThat(recovery.waiting(next)).containsExactly(address(c));
    assertThat(recovery.activate(next, Map.of())).isFalse();
    assertThat(recovery.activate(next, Map.of(address(c), Disposition.KEEP))).isTrue();
    for (int i = 1; i < 4; i++) assertThat(pick(next, i).getMovesList()).isEmpty();
    assertThat(pick(next, 4).getMovesCount()).isOne();
    assertThat(scalar("select last_batch_tick from gs_command_region")).isZero();
  }

  @Test
  void failedStepCannotUndoALaterPathBreakAndOlderWaitingInputIsNotDroppedByRefusedStepBack() {
    var c = player(OWNER, 2);
    save(c);
    var batch = seal(pick(OWNER, 0), true);
    var east = next(c, 2);
    save(east);
    var back = next(c, 3).toBuilder().setPathNumber(2).build();
    // A step back replaces lower waiting paths even at capacity.
    var backInput = new Input(back, Kind.STEP_BACK, null, 0, 1, 0, 0);
    assertThat(store.save(List.of(backInput)).getFirst().orElseThrow().decision())
        .isEqualTo(Admission.ACCEPT);
    assertThat(scalar("select count(*) from gs_command_history where reason='STEP_BACK'")).isOne();
    var newer = next(c, 4).toBuilder().setPathNumber(3).build();
    assertThat(save(newer).decision()).isEqualTo(Admission.NO_PLACE);
    store.finish(OWNER, batch, Optional.empty());
    assertThat(scalar("select broken_path from gs_command_actor")).isEqualTo(3);
    assertThat(save(next(c, 5)).decision()).isEqualTo(Admission.EARLIER_STEP_FAILED);
    assertThat(save(next(c, 6).toBuilder().setPathNumber(4).build()).decision())
        .isEqualTo(Admission.ACCEPT);
  }

  @Test
  void refusedStepBackDoesNotDropOlderWork() {
    var c = player(OWNER, 1);
    save(c);
    var back = next(c, 2).toBuilder().setPathNumber(2).setCommandId(id(1234567)).build();
    assertThat(
            store
                .save(List.of(new Input(back, Kind.STEP_BACK, null, 0, 1, 0, 0)))
                .getFirst()
                .orElseThrow()
                .decision())
        .isEqualTo(Admission.REFUSED_ID);
    assertThat(pick(OWNER, 0).getMoves(0).getCommandId()).isEqualTo(c.getCommandId());
  }

  @Test
  void fiftySendersUseTenConnectionsAndCompeteWithIdle() throws Exception {
    var players = IntStream.range(0, 50).mapToObj(i -> player(OWNER, 1)).toList();
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var latch = new CountDownLatch(1);
      var saves =
          players.stream()
              .map(c ->
                  threads.submit(() -> {
                    latch.await();
                    for (int attempt = 0; attempt < 30; attempt++) {
                      var reply = store.save(List.of(step(c))).getFirst();
                      if (reply.isPresent()) return reply.get();
                      Thread.sleep(5);
                    }
                    throw new AssertionError("Region remained busy");
                  }))
              .toList();
      var clock =
          threads.submit(() -> {
            latch.await();
            return pick(OWNER, 0);
          });
      latch.countDown();
      var picked = clock.get(10, TimeUnit.SECONDS);
      boolean idle = picked != null && picked.getMovesCount() == 0;
      for (var result : saves) {
        var reply = result.get(15, TimeUnit.SECONDS);
        assertThat(reply.decision()).isEqualTo(Admission.ACCEPT);
        // The clock can close tick 0 while a command is being saved. Tick 1 still takes it.
        assertThat(reply.stored().orElseThrow().firstTick()).isBetween(0L, idle ? 1L : 0L);
      }
      assertThat(pick(OWNER, idle ? 1 : 0).getMovesCount()).isEqualTo(50);
    }
  }

  @Test
  void quietRegionsAdvanceAtTheSchedulerCadenceAndResumeUnderANewOwner() {
    var targets = new ArrayList<Target>();
    targets.add(target(OWNER));
    for (int i = 0; i < 3; i++) {
      targets.add(
          target(OWNER.toBuilder().setRegion(REGION.toBuilder().setRegionId(uuid())).build()));
    }
    var recovery = new PostgresRegionCommands(db, "commands", () -> targets, Duration.ofSeconds(5));
    var sample = new ConcurrentLinkedQueue<Long>();
    var advanced = new ConcurrentLinkedQueue<QuietAdvance>();
    try (var clock = quietClock(recovery, sample, advanced)) {
      clock.start();
      await()
          .atMost(Duration.ofSeconds(10))
          .until(() -> scalar("select count(*) from gs_command_region where last_tick>=11") == 4);
    }
    var before = recovery.targets();
    var last = quietTicks();
    assertThat(before).hasSize(4);
    assertThat(advanced).hasSizeGreaterThanOrEqualTo(48);
    for (var target : targets) {
      var ticks =
          advanced.stream()
              .filter(a -> a.turn().getOwner().getRegion().equals(target.region()))
              .limit(12)
              .toList();
      assertThat(ticks).as("quiet ticks for %s", target.region()).hasSize(12);
      // The first quiet tick may be immediate. A delayed clock can catch up for up to a
      // second before RegionRun reanchors its due time, so measure eleven intervals
      // with that tolerance instead of a flaky maximum or exact per-tick delay.
      long minimumNanos = TimeUnit.MILLISECONDS.toNanos(11L * target.intervalMs() - 1000);
      assertThat(ticks.getLast().observedNanos() - ticks.getFirst().observedNanos())
          .as("quiet cadence for %s", target.region())
          .isGreaterThanOrEqualTo(minimumNanos);
    }
    assertThat(sample).isNotEmpty();
    var sorted = sample.stream().sorted().toList();
    System.out.printf(
        "QUIET REGIONS count=4 cadence=250ms advances=%d selections=%d median-us=%d max-us=%d%n",
        advanced.size(),
        sorted.size(),
        TimeUnit.NANOSECONDS.toMicros(sorted.get(sorted.size() / 2)),
        TimeUnit.NANOSECONDS.toMicros(sorted.getLast()));

    advanced.clear();
    try (var restarted = quietClock(recovery, new ConcurrentLinkedQueue<>(), advanced)) {
      restarted.start();
      await()
          .atMost(Duration.ofSeconds(10))
          .until(() -> {
            var ticks = quietTicks();
            return last.entrySet().stream()
                .allMatch(e -> ticks.get(e.getKey()) >= e.getValue() + 2);
          });
    }
    var after = quietTicks();
    for (var target : before) {
      var id = UUID.fromString(target.region().getRegionId());
      var oldOwner = target.prior().orElseThrow();
      var commits =
          advanced.stream()
              .map(QuietAdvance::turn)
              .filter(t -> t.getOwner().getRegion().equals(target.region()))
              .toList();
      assertThat(commits)
          .extracting(CommandTurn::getTickId)
          .containsExactlyElementsOf(
              java.util.stream.LongStream.rangeClosed(last.get(id) + 1L, after.get(id))
                  .boxed()
                  .toList());
      assertThat(commits)
          .allSatisfy(t -> {
            assertThat(t.getOwner().getOwnerCount()).isEqualTo(oldOwner.getOwnerCount() + 1);
            assertThat(t.getOwner().getExecutorFence()).isNotEqualTo(oldOwner.getExecutorFence());
            assertThat(t.getOwner().getRegionEpoch()).isEqualTo(oldOwner.getRegionEpoch());
          });
      assertThat(recovery.pickOrAdvance(List.of(turn(oldOwner, after.get(id) + 1L)), BUDGET))
          .isEmpty();
    }
    assertThat(quietTicks()).isEqualTo(after);
    assertThat(scalar("select count(*) from gs_command_batch")).isZero();
    assertThat(scalar("select count(*) from gs_tick_notice")).isZero();
    assertThat(scalar("select count(*) from gs_command_history")).isZero();
  }

  private static Map<UUID, Integer> quietTicks() {
    return db.fetch("select region_id,last_tick from gs_command_region")
        .intoMap(
            row -> row.get("region_id", UUID.class), row -> row.get("last_tick", Integer.class));
  }

  private record QuietAdvance(CommandTurn turn, long observedNanos) {}

  private static RegionScheduler quietClock(
      PostgresRegionCommands store,
      ConcurrentLinkedQueue<Long> sample,
      ConcurrentLinkedQueue<QuietAdvance> advanced) {
    var commands = mock(RegionCommands.class);
    when(commands.pickOrAdvance(any(), any()))
        .thenAnswer(call -> {
          long start = System.nanoTime();
          var result = store.pickOrAdvance(call.getArgument(0), call.getArgument(1));
          long observed = System.nanoTime();
          sample.add(observed - start);
          result.keySet().forEach(t -> advanced.add(new QuietAdvance(t, observed)));
          return result;
        });
    var leases = mock(RegionLeases.class);
    var grant = mock(RegionLeases.Lease.class);
    when(grant.correlation()).thenReturn(TOKEN);
    when(grant.current()).thenReturn(true);
    when(leases.acquire(any(), anyLong(), anyLong())).thenReturn(Optional.of(grant));
    var calls = mock(RegionCalls.class);
    when(calls.settle(any(), any()))
        .thenReturn(
            SettleRegionResponse.newBuilder()
                .setInstalledWithoutMoves(Empty.getDefaultInstance())
                .build());
    when(calls.settleItems(any(), any()))
        .thenReturn(
            RegionItemsServiceSettleRegionResponse.newBuilder()
                .setInstalledWithoutItems(Empty.getDefaultInstance())
                .build());
    return new RegionScheduler(
        commands,
        store,
        leases,
        mock(RegionSessions.class),
        calls,
        new RegionSettings(250, 80, 60000, 8, 2, 4, 4, 3, 256, 128, 8));
  }

  @Test
  void oneHundredClocksShareACommitBusyAndBrokenRowsAreIsolated() throws Exception {
    List<RegionOwner> owners = new ArrayList<>();
    owners.add(OWNER);
    for (int i = 1; i < 100; i++) {
      var owner = OWNER.toBuilder().setRegion(REGION.toBuilder().setRegionId(uuid())).build();
      activate(owner);
      owners.add(owner);
    }
    TRANSACTIONS.set(0);
    assertThat(store.pickOrAdvance(owners.stream().map(o -> turn(o, 0)).toList(), BUDGET))
        .hasSize(100);
    assertThat(TRANSACTIONS).hasValue(1);
    var turns = owners.stream().map(o -> turn(o, 1)).toList();
    var slow = player(OWNER, 1);
    var fast = player(owners.get(1), 1);
    try (var connection = POOL.getConnection()) {
      connection.setAutoCommit(false);
      DSL.using(connection, SQLDialect.POSTGRES)
          .fetchSingle(
              "select * from gs_command_region where region_id=?::uuid for update",
              REGION.getRegionId());
      assertThat(store.pickOrAdvance(turns, BUDGET)).hasSize(99);
      var result = store.save(List.of(step(slow), step(fast)));
      assertThat(result.getFirst()).isEmpty();
      assertThat(result.getLast().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
      Thread.sleep(2000);
      connection.rollback();
    }
    assertThat(pick(OWNER, 1).getMovesCount()).isZero();
    db.execute(
        "alter table gs_command_region add constraint broken_clock check (region_id<>?::uuid or last_tick<2) not valid"
            .replace("?::uuid", "'" + REGION.getRegionId() + "'::uuid"));
    try {
      var due = owners.stream().map(o -> turn(o, 2)).toList();
      assertThat(store.pickOrAdvance(due, BUDGET)).hasSize(99);
      assertThat(pick(OWNER, 3)).isNull();
    } finally {
      db.execute("alter table gs_command_region drop constraint broken_clock");
    }
  }

  private static void saveServiceCommand() {
    saveServiceCommand(db);
  }

  private static void saveServiceCommand(DSLContext context) {
    context.execute(
        """
        insert into gs_region_command(tenant_id,game_instance_id,region_id,region_epoch,namespace_id,actor_id,
             command_id,command_revision,actor_order,due_tick_id,first_tick,accepted_at,priority,cost,
             depends_on_place,is_step,playable_state_scope,content_fingerprint,normalized_request,
             source_kind,lane,state)
          select tenant_id,game_instance_id,region_id,region_epoch,namespace_id,actor_id,
             uuidv7(),1,1,0,0,now(),0,1,false,false,'SHARED',sha256('timer'),'timer',
             'automation-scripting-service','EFFECT','WAITING' from gs_command_actor
        """);
  }

  @Test
  void serviceWorkKeepsTheWholeResetFencedIncludingPlayerRows() {
    var c = player(OWNER, 1);
    save(c);
    saveServiceCommand();
    assertResetBlocked();
    assertThat(scalar("select count(*) from gs_region_command where state='WAITING'")).isEqualTo(2);
    assertThat(scalar("select places_used from gs_command_session")).isOne();
    assertThat(scalar("select broken_path from gs_command_actor")).isZero();
  }

  @Test
  void eligibleServiceWorkIsNeitherAMoveNorIdleAndNeverConsumesPlayerCapacity() {
    var c = player(OWNER, 1);
    var other = OWNER.toBuilder().setRegion(REGION.toBuilder().setRegionId(uuid())).build();
    activate(other);
    saveServiceCommand();
    assertThat(store.pickOrAdvance(List.of(turn(OWNER, 0), turn(other, 0)), BUDGET))
        .containsOnlyKeys(turn(other, 0));
    assertThat(
            scalar("select count(*) from gs_command_region where last_tick=-1 and state='STALLED'"))
        .isOne();
    assertThat(store.waiting(OWNER)).isEmpty();
    var row = db.fetchSingle("select * from gs_region_command");
    CommandSql.transaction(
        db,
        tx -> {
          CommandCompletion.archive(
              tx,
              List.of(CommandCompletion.End.drop(row, State.NOT_APPLIED, "CANCELLED", 0)),
              null,
              true);
          return true;
        });
    assertThat(scalar("select count(*) from gs_command_history where subject_id is null")).isOne();
    assertThat(scalar("select places_used from gs_command_session")).isZero();
    var notice = store.pending(1).iterator().next();
    assertThat(notice.recipientKind()).isEqualTo(RegionCommands.RecipientKind.SERVICE);
    assertThat(notice.recipient()).isEqualTo("automation-scripting-service");
    assertThat(notice.results().getFirst().address()).isEmpty();
    store.acknowledgeNotices(List.of(notice.id()));
    assertThat(store.pending(1)).isEmpty();
    assertThat(save(c).decision()).isEqualTo(Admission.NOT_OWNER);
  }

  private Instant cutoff() {
    return db.fetchSingle("select refuse_before from gs_command_cutoff where singleton")
        .get(0, OffsetDateTime.class)
        .toInstant();
  }

  @Test
  void restoreBlocksCutoffAndPartitionRemovalUntilReconciled() throws Exception {
    long old = 4 * CommandHistory.PIECE_MS;
    db.fetch("select gs_prepare_command_piece(?::bigint)", old);
    db.execute(
        "update gs_command_cutoff set restore_pending=true, refuse_before=now()-interval '4"
            + " hours'");
    var original = cutoff();
    history.prepare();
    assertThat(history.health().missingPieces()).isZero();
    assertThat(history.clean(NO_HOLDS)).isEmpty();
    assertThat(cutoff()).isEqualTo(original);
    assertThat(db.fetchSingle("select gs_drop_command_piece(?::bigint)", old).get(0, Boolean.class))
        .isFalse();

    db.execute("update gs_command_cutoff set restore_pending=false");
    try (var connection = POOL.getConnection()) {
      var observer = DSL.using(connection, SQLDialect.POSTGRES);
      // Another transaction cannot change the restore flag between clearance and each drop.
      CommandHistory.Clearance verifyLock =
          (tx, start, end) -> {
            assertThat(
                    observer
                        .fetch("select singleton from gs_command_cutoff for update skip locked")
                        .size())
                .isZero();
            return true;
          };
      assertThat(history.clean(verifyLock)).contains(Instant.ofEpochMilli(old));
    }
    assertThat(cutoff()).isAfter(original);
  }

  @Test
  void cleanupSkipsALockedPieceWithoutHoldingUpItsNeighbor() throws Exception {
    long busy = 2 * CommandHistory.PIECE_MS;
    long next = busy + CommandHistory.PIECE_MS;
    db.fetch("select gs_prepare_command_piece(?::bigint)", busy);
    db.fetch("select gs_prepare_command_piece(?::bigint)", next);
    try (var connection = POOL.getConnection()) {
      connection.setAutoCommit(false);
      DSL.using(connection, SQLDialect.POSTGRES)
          .fetch("select pg_advisory_xact_lock(?::bigint)", busy);
      assertThat(history.clean(NO_HOLDS))
          .contains(Instant.ofEpochMilli(next))
          .doesNotContain(Instant.ofEpochMilli(busy));
      connection.rollback();
    }
    assertThat(history.clean(NO_HOLDS)).contains(Instant.ofEpochMilli(busy));
  }

  @Test
  void sealedOldCommandKeepsItsPieceUntilTwoHoursAfterFinishAndNeverExecutesTwice() {
    long created = System.currentTimeMillis() - Duration.ofHours(3).toMillis();
    db.execute("update gs_command_cutoff set refuse_before=now()-interval '4 hours'");
    history.prepare();
    var c = player(OWNER, 2).toBuilder().setCommandId(id(created)).build();
    assertThat(save(c).decision()).isEqualTo(Admission.ACCEPT);
    var piece = Instant.ofEpochMilli(created - created % CommandHistory.PIECE_MS);
    // Moving the cutoff past a waiting command must leave its destination intact.
    assertThat(history.clean(NO_HOLDS)).doesNotContain(piece);
    var advanced = cutoff();
    assertThat(advanced).isAfter(Instant.ofEpochMilli(created));
    var batch = seal(pick(OWNER, 0), false);
    db.execute("update gs_command_cutoff set keep_for=interval '6 hours'");
    assertThat(history.clean(NO_HOLDS)).doesNotContain(piece);
    assertThat(cutoff()).isEqualTo(advanced);
    store.finish(OWNER, batch, answers(batch));
    assertThat(history.clean(NO_HOLDS)).doesNotContain(piece);
    assertThat(save(c).stored().orElseThrow().state()).isEqualTo(State.APPLIED);
    // Move the test evidence through time without waiting for two hours on the build host.
    db.execute("update gs_command_history set finished_at=now()-interval '119 minutes'");
    assertThat(history.clean(NO_HOLDS)).doesNotContain(piece);
    db.execute("update gs_command_history set finished_at=now()-interval '121 minutes'");
    assertThat(history.clean((tx, start, end) -> false)).doesNotContain(piece);
    assertThat(history.clean(NO_HOLDS)).contains(piece);
    assertThat(save(c).reason()).isEqualTo("EXPIRED_UNKNOWN");
    assertThat(store.status(step(c)).reason()).isEqualTo("EXPIRED_UNKNOWN");
    assertThat(save(c.toBuilder().setSessionSequence(2).build()).decision())
        .isEqualTo(Admission.REFUSED_ID);
    assertThat(scalar("select count(*) from gs_region_command")).isZero();
    assertThat(store.pending(10)).hasSize(2);
    assertThatThrownBy(() -> store.finish(OWNER, batch, answers(batch)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(history.health().missingPieces()).isZero();
  }

  @Test
  void catalogStaysSealedAcrossPieceCreationAndDropButRejectsDetachedOrChangedPieces() {
    String sealed =
        "select catalog_bytes=gs_runtime_family_catalog_bytes(catalog_epoch) from"
            + " game_session_runtime_family_catalog_epoch order by catalog_epoch desc limit 1";
    assertThat(db.fetchSingle(sealed).get(0, Boolean.class)).isTrue();
    db.fetch("select gs_prepare_command_piece(900000)");
    assertThat(db.fetchSingle(sealed).get(0, Boolean.class)).isTrue();
    db.execute("alter table gs_history_900000 add constraint extra check (ordinal<500)");
    assertThatThrownBy(() -> db.fetchSingle(sealed)).isInstanceOf(DataAccessException.class);
    db.execute("alter table gs_history_900000 drop constraint extra");
    db.execute("alter table gs_command_history detach partition gs_history_900000");
    try {
      assertThatThrownBy(() -> db.fetchSingle(sealed)).isInstanceOf(DataAccessException.class);
    } finally {
      db.execute("drop table gs_history_900000");
    }
    assertThat(db.fetchSingle(sealed).get(0, Boolean.class)).isTrue();
  }

  @Test
  void successorLookObservesAnInheritedMoveWithoutAnotherCommandOrNotice() throws Exception {
    var old = player(OWNER, 2);
    save(old);
    var batch = seal(pick(OWNER, 0), false);
    store.closeForTransfer(OWNER, address(old));
    var successor =
        next(old, 1).toBuilder()
            .setBindingGeneration("2")
            .setFrontEndGeneration(2)
            .setPlayer(old.getPlayer().toBuilder().setSessionId(uuid()))
            .build();
    open(successor, 2);

    var snapshot = new CountDownLatch(1);
    var checks = new AtomicInteger();
    var reads =
        DSL.using(
            db.configuration()
                .deriveAppending(
                    ExecuteListener.onExecuteEnd(ctx -> {
                      checks.incrementAndGet();
                      snapshot.countDown();
                    })));
    var client = mock(RegionLookClient.class);
    when(client.look(any(), any()))
        .thenAnswer(call -> {
          ResolveRegionLookRequest request = call.getArgument(0);
          assertThat(request.getFloor().getCommittedTick()).isZero();
          assertThat(request.getWorld().getLastWorkTick()).isZero();
          return RegionPlayerLookIntegrationTest.answer(request);
        });
    try (var workers = Executors.newSingleThreadScheduledExecutor()) {
      var socket =
          new RegionPlayerCommands(
              new RegionPlayerCommands.Binding(
                  address(successor), successor.getPlayer(), 101, 0, 1, 1000),
              OWNER,
              () -> true,
              () -> false,
              mock(RegionIntake.class),
              new RegionPlayerLook(reads, client),
              workers,
              () -> OWNER);
      var reply = new CompletableFuture<TextCommandInterpretationResult>();
      var look = new TextCommand(TextCommandType.LOOK, List.of(), "look");
      assertThat(socket.receive(look, reply::complete)).isTrue();
      assertThat(snapshot.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(reply).isNotDone();
      store.finish(OWNER, batch, answers(batch));
      var results = store.pending(1).iterator().next().results();
      assertThat(results)
          .singleElement()
          .satisfies(result -> {
            assertThat(result.address()).contains(address(old));
            assertThat(result.state()).isEqualTo(State.APPLIED);
          });
      assertThat(reply.get(3, TimeUnit.SECONDS).commandResult().accepted()).isTrue();
      assertThat(checks.get()).isBetween(2, 6);
      verify(client).look(any(), any());
    }
  }

  @Test
  void transferGetsOnlyTheBrokenPathWhileOriginalHolderGetsItsCommand() {
    var old = player(OWNER, 2);
    save(old);
    var batch = seal(pick(OWNER, 0), true);
    store.closeForTransfer(OWNER, address(old));
    var successor =
        next(old, 1).toBuilder()
            .setBindingGeneration("2")
            .setFrontEndGeneration(2)
            .setPlayer(old.getPlayer().toBuilder().setSessionId(uuid()))
            .build();
    open(successor, 2);
    store.finish(OWNER, batch, Optional.empty());
    var results = store.pending(1).iterator().next().results();
    assertThat(results).hasSize(2);
    assertThat(results.getFirst().commandId()).isEqualTo(old.getCommandId());
    assertThat(results.getFirst().address()).contains(address(old));
    assertThat(results.getLast().address()).contains(address(successor));
    assertThat(results.getLast().commandId()).isEmpty();
    assertThat(results.getLast().brokenPath()).contains(1L);
    store.breakPath(
        OWNER, old.getPlayer().getPlayableStateNamespaceId(), old.getPlayer().getCharacterId(), 2);
    var notice = store.pending(1).iterator().next();
    assertThat(notice.results().getFirst().commandId()).isEmpty();
    assertThat(notice.results().getFirst().brokenPath()).contains(2L);
    var otherNotice = store.pending(1).iterator().next();
    assertThat(otherNotice.id()).isNotEqualTo(notice.id());
    TRANSACTIONS.set(0);
    store.acknowledgeNotices(List.of(notice.id(), otherNotice.id()));
    assertThat(TRANSACTIONS).hasValue(1);
    assertThat(store.pending(10)).isEmpty();
  }

  @Test
  void discoveryOfAnOpenBatchCannotAuthorizeAStaleInstallationAfterFinish() {
    save(player(OWNER, 3));
    var batch = seal(pick(OWNER, 0), false);
    var assigned = new Target(REGION, 2, Optional.empty(), 100);
    var recovery =
        new PostgresRegionCommands(db, "commands", () -> List.of(assigned), Duration.ofSeconds(5));
    var masked = recovery.targets().iterator().next();
    assertThat(masked.openBatch()).isTrue();
    assertThat(masked.epoch()).isEqualTo(OWNER.getRegionEpoch());
    assertThat(masked.intervalMs()).isEqualTo(250);

    store.finish(OWNER, batch, answers(batch));
    assertThatThrownBy(() -> recovery.install(masked, NEXT, NEXT_TOKEN))
        .isInstanceOf(IllegalStateException.class);
    assertThat(store.active(OWNER, TOKEN, "commands")).isTrue();
    var revealed = recovery.targets().iterator().next();
    assertThat(revealed.openBatch()).isFalse();
    assertThat(revealed.epoch()).isEqualTo(2);
    assertThat(revealed.intervalMs()).isEqualTo(100);
  }

  @Test
  void stallBeforeSealKeepsTheWaitingCommandAndDoesNotAdvance() {
    save(player(OWNER, 3));
    store.stall(OWNER, "SEAL SQLSTATE 23514");
    assertThat(connect().targets()).isEmpty();
    assertThat(scalar("select last_tick from gs_command_region")).isEqualTo(-1);
    assertThat(scalar("select count(*) from gs_region_command where state='WAITING'")).isOne();
    assertThat(scalar("select count(*) from gs_command_batch")).isZero();
    assertThat(scalar("select count(*) from gs_command_history")).isZero();
  }

  @Test
  void ownerIdentityAndEpochResetAreFenced() {
    assertThat(store.active(OWNER, TOKEN, "commands")).isTrue();
    assertThat(store.active(OWNER, "b".repeat(64), "commands")).isFalse();
    assertThat(store.active(OWNER, TOKEN, "another")).isFalse();
    var c = player(OWNER, 2);
    save(c);
    var batch = seal(pick(OWNER, 0), false);
    var next = EIGHT.toBuilder().setRegionEpoch(2).setOwnerCount(2).build();
    var target = new Target(REGION, 2, Optional.of(OWNER), 100);
    assertThatThrownBy(() -> store.install(target, next, "b".repeat(64)))
        .isInstanceOf(IllegalStateException.class);
    store.finish(OWNER, batch, answers(batch));
    var waiting = next(c, 2);
    assertThat(save(waiting).decision()).isEqualTo(Admission.ACCEPT);
    var installed = store.install(target, next, "b".repeat(64));
    assertThat(connect().install(target, next, "b".repeat(64))).isEqualTo(installed);
    assertThat(installed.lastTick()).isEqualTo(-1);
    assertThat(store.active(next, "b".repeat(64), "commands")).isFalse();
    assertThat(store.activate(next, Map.of())).isTrue();
    assertThat(store.status(step(next(c, 3))).stored()).isEmpty();
    assertThat(scalar("select count(*) from gs_command_history where state='LOST_BEFORE_STAGING'"))
        .isZero();
    assertCancelled(waiting, "EPOCH_CHANGED", 1);
    assertThat(scalar("select count(*) from gs_command_history where region_epoch=1")).isEqualTo(2);
    assertThat(scalar("select count(*) from gs_command_history where state='APPLIED'")).isOne();
    assertThat(scalar("select count(*) from gs_region_command")).isZero();
    assertThat(scalar("select last_actor_order from gs_command_actor where last_step_tick is null"))
        .isEqualTo(2);
    assertThat(save(waiting.toBuilder().setExpectedOwner(next).build()).stored())
        .isEqualTo(store.status(step(waiting)).stored());
    var stale = next(c, 3).toBuilder().setExpectedOwner(next).build();
    assertThat(save(stale).decision()).isEqualTo(Admission.EARLIER_STEP_FAILED);
    var fresh = next(stale, 4).toBuilder().setPathNumber(2).build();
    assertThat(save(fresh).decision()).isEqualTo(Admission.ACCEPT);
    assertThat(pick(next, 0).getMovesList())
        .extracting(PickedMove::getCommandId)
        .containsExactly(fresh.getCommandId());
  }

  private void assertCancelled(ForwardedCommand c, String reason, long path) {
    var outcome = store.status(step(c)).stored().orElseThrow();
    assertThat(outcome.state()).isEqualTo(State.NOT_APPLIED);
    assertThat(outcome.reason()).isEqualTo(reason);
    assertThat(outcome.version()).isEmpty();
    assertThat(scalar("select places_used from gs_command_session")).isZero();
    assertThat(scalar("select broken_path from gs_command_actor")).isEqualTo((int) path);
    var results =
        store.pending(20).stream()
            .flatMap(n -> n.results().stream())
            .filter(result -> result.commandId().equals(c.getCommandId()))
            .toList();
    assertThat(results).hasSize(1);
    var notice = results.getFirst();
    assertThat(notice.address()).contains(address(c));
    assertThat(notice.state()).isEqualTo(State.NOT_APPLIED);
    assertThat(notice.reason()).isEqualTo(reason);
    assertThat(notice.brokenPath()).contains(path);
  }

  @Test
  void sealWinningAgainstResetMustFinishInTheOriginalEpoch() throws Exception {
    var c = player(OWNER, 1);
    save(c);
    var picked = pick(OWNER, 0);
    var next = NEXT.toBuilder().setRegionEpoch(2).build();
    var target = new Target(REGION, 2, Optional.of(OWNER), 250);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var held =
          hold(workers, tx -> RegionBatch.seal(tx, picked, plan(picked, false)).orElseThrow());
      var reset = awaitLockWait(workers.submit(() -> store.install(target, next, NEXT_TOKEN)));
      var batch = held.commit();
      assertThatThrownBy(() -> reset.get(10, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      assertThat(store.active(OWNER, TOKEN, "commands")).isTrue();
      assertThat(store.status(step(c)).stored().orElseThrow().state()).isEqualTo(State.IN_BATCH);
      assertThat(store.pending(1)).isEmpty();
      store.finish(OWNER, batch, answers(batch));
      assertThat(store.install(target, next, NEXT_TOKEN).lastTick()).isEqualTo(-1);
      assertThat(store.activate(next, Map.of())).isTrue();
      assertThat(store.status(step(c)).stored().orElseThrow().state()).isEqualTo(State.APPLIED);
      assertThat(scalar("select count(*) from gs_command_history")).isOne();
      assertThat(scalar("select broken_path from gs_command_actor")).isZero();
    }
  }

  @Test
  void resetClosingIntakeBeforeSealWinsOnce() throws Exception {
    var c = player(OWNER, 1);
    save(c);
    var picked = pick(OWNER, 0);
    var next = NEXT.toBuilder().setRegionEpoch(2).build();
    var target = new Target(REGION, 2, Optional.of(OWNER), 250);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      // Existing intake keeps the installation waiting after the CLOSING commit.
      var intake = hold(workers, tx -> admit(tx, step(c)));
      var reset = awaitLockWait(workers.submit(() -> store.install(target, next, NEXT_TOKEN)));
      assertThat(regionState()).isEqualTo("CLOSING");
      var seal = workers.submit(() -> store.seal(picked, plan(picked, false)));
      intake.commit();
      assertThat(reset.get(10, TimeUnit.SECONDS).lastTick()).isEqualTo(-1);
      assertThatThrownBy(() -> seal.get(10, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      assertThat(scalar("select count(*) from gs_command_batch")).isZero();
      assertCancelled(c, "EPOCH_CHANGED", 1);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "update gs_region_command set region_epoch=3",
        "update gs_command_session set front_end_generation=2",
        "update gs_command_actor set open_binding_generation=null",
        "delete from gs_command_session",
        "update gs_command_cutoff set restore_pending=true"
      })
  void inconclusiveWaitingWorkKeepsThePriorEpochFenced(String change) {
    var c = player(OWNER, 1);
    save(c);
    db.execute(change);
    assertResetBlocked();
    assertThat(store.status(step(c)).stored().orElseThrow().state()).isEqualTo(State.WAITING);
    assertThat(scalar("select broken_path from gs_command_actor")).isZero();
  }

  @Test
  void anAbsentBatchPointerDoesNotProveSettlement() {
    var c = player(OWNER, 2);
    save(c);
    seal(pick(OWNER, 0), false);
    save(next(c, 2));
    db.execute("update gs_command_region set open_batch_id=null");
    assertResetBlocked();
    assertThat(scalar("select count(*) from gs_region_command")).isEqualTo(2);
    assertThat(scalar("select places_used from gs_command_session")).isEqualTo(2);
  }

  private void assertResetBlocked() {
    var next = NEXT.toBuilder().setRegionEpoch(2).build();
    var target = new Target(REGION, 2, Optional.of(OWNER), 250);
    assertThatThrownBy(() -> store.install(target, next, NEXT_TOKEN))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionState()).isEqualTo("CLOSING");
    assertThat(scalar("select region_epoch from gs_command_region")).isOne();
    assertThat(scalar("select count(*) from gs_command_history")).isZero();
    assertThat(store.pending(1)).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = HolderEvidence.class,
      names = {"SERVED", "GONE", "CRASHED", "NO_REPLY"})
  void holderEvidenceAloneKeepsTheOriginalCommandAndFinishesOnce(HolderEvidence evidence) {
    var c = player(OWNER, 1);
    save(c);
    store.install(TAKEOVER, NEXT, NEXT_TOKEN);
    var holder = store.waiting(NEXT).getFirst();
    var keep =
        CommandTransitions.waitingAfterHandoff(
            holder.holder(), Optional.of(holder.holder()), evidence, Duration.ofSeconds(51));
    assertThat(keep).isEqualTo(Disposition.KEEP);
    assertThatThrownBy(() -> store.activate(OWNER, Map.of(holder, keep)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(store.activate(NEXT, Map.of(holder, keep))).isTrue();
    assertThat(connect().activate(NEXT, Map.of(holder, keep))).isTrue();
    assertThat(store.status(step(c)).stored().orElseThrow().state()).isEqualTo(State.WAITING);
    assertThat(scalar("select places_used from gs_command_session")).isOne();
    assertThat(store.pending(1)).isEmpty();
    var batch = seal(pick(NEXT, 0), false);
    assertThat(batch.plans().getFirst().getMove().getCommandId()).isEqualTo(c.getCommandId());
    var outcome = store.finish(NEXT, batch, answers(batch));
    assertThat(connect().finish(NEXT, batch, answers(batch))).isEqualTo(outcome);
    assertThat(store.status(step(c)).stored().orElseThrow().state()).isEqualTo(State.APPLIED);
    assertThat(scalar("select count(*) from gs_command_history")).isOne();
    assertThat(scalar("select places_used from gs_command_session")).isZero();
    assertThat(store.pending(2)).hasSize(1);
    assertThat(pick(NEXT, 1).getMovesList()).isEmpty();
  }

  @Test
  void disconnectClosesIntakeButTheSavedMoveSurvivesOwnerReplacement() {
    var c = player(OWNER, 2);
    save(c);
    var original = address(c);
    store.end(original, EndReason.DISCONNECTED);
    connect().end(original, EndReason.DISCONNECTED);
    assertThat(store.drained()).isEmpty();
    assertThat(save(next(c, 2)).decision()).isEqualTo(Admission.STALE_BINDING);
    var recovery = connect();
    recovery.install(TAKEOVER, NEXT, NEXT_TOKEN);
    assertThat(recovery.waiting(NEXT)).containsExactly(original);
    assertThat(recovery.activate(NEXT, Map.of(original, Disposition.KEEP))).isTrue();
    assertThat(scalar("select places_used from gs_command_session")).isOne();
    assertThat(scalar("select broken_path from gs_command_actor")).isZero();
    assertThat(recovery.pending(1)).isEmpty();
    var batch = seal(pick(NEXT, 0), false);
    assertThat(batch.plans().getFirst().getMove().getCommandId()).isEqualTo(c.getCommandId());
    assertThat(recovery.drained()).isEmpty();
    var result = recovery.finish(NEXT, batch, answers(batch));
    assertThat(result.getFirst().state()).isEqualTo(State.APPLIED);
    assertThat(connect().finish(NEXT, batch, answers(batch))).isEqualTo(result);
    assertThat(scalar("select count(*) from gs_command_history")).isOne();
    assertThat(connect().drained()).containsExactly(original);
    recovery.acknowledgeTeardown(original);
    assertThat(store.drained()).isEmpty();
  }

  @Test
  void independentAccountEndStillCancelsDisconnectedWaitingWork() {
    var c = player(OWNER, 1);
    save(c);
    var original = address(c);
    store.end(original, EndReason.DISCONNECTED);
    assertThat(store.drained()).isEmpty();
    connect().end(original, EndReason.ENDED_BY_ACCOUNT);
    store.end(original, EndReason.DISCONNECTED);
    assertThat(store.drained()).containsExactly(original);
    var result = store.status(step(c)).stored().orElseThrow();
    assertThat(result.state()).isEqualTo(State.NOT_APPLIED);
    assertThat(result.reason()).isEqualTo("ENDED_BY_ACCOUNT");
    assertThat(scalar("select count(*) from gs_command_history")).isOne();
    assertThat(pick(OWNER, 0).getMovesList()).isEmpty();
  }

  @Test
  void independentEpochChangeBreaksEachStepOnceBeforeOpening() {
    var c = player(OWNER, 2);
    var second = next(c, 2).toBuilder().setPathNumber(3).build();
    save(c);
    save(second);
    var successor = NEXT.toBuilder().setRegionEpoch(2).build();
    var target = new Target(REGION, 2, Optional.of(OWNER), 250);
    store.install(target, successor, NEXT_TOKEN);
    assertThat(store.activate(successor, Map.of())).isTrue();
    assertThat(connect().activate(successor, Map.of())).isTrue();
    assertThat(scalar("select count(*) from gs_command_history where state='NOT_APPLIED'"))
        .isEqualTo(2);
    assertCancelled(second, "EPOCH_CHANGED", 3);
    assertThat(store.status(step(c)).stored().orElseThrow().reason()).isEqualTo("EPOCH_CHANGED");
    assertThat(open(c.toBuilder().setExpectedOwner(successor).build(), 2).path()).isEqualTo(4);
    assertThat(save(next(second, 3).toBuilder().setExpectedOwner(successor).build()).decision())
        .isEqualTo(Admission.EARLIER_STEP_FAILED);
  }

  @Test
  void crashEvidenceCannotCancelWorkCarriedByATransfer() {
    var c = player(OWNER, 1);
    save(c);
    store.closeForTransfer(OWNER, address(c));
    var moved =
        c.toBuilder()
            .setBindingGeneration("2")
            .setPlayer(c.getPlayer().toBuilder().setSessionId(uuid()))
            .build();
    open(moved, 1);
    store.install(TAKEOVER, NEXT, NEXT_TOKEN);
    assertThat(store.activate(NEXT, Map.of(address(c), Disposition.KEEP))).isFalse();
    assertThat(regionState()).isEqualTo("SETTLING");
    assertThat(store.activate(NEXT, Map.of(address(moved), Disposition.KEEP))).isTrue();
    assertThat(store.pending(1)).isEmpty();
    assertThat(scalar("select broken_path from gs_command_actor")).isZero();
    assertThat(scalar("select places_used from gs_command_session")).isOne();
    var pick = pick(NEXT, 0);
    assertThat(pick.getMoves(0).getCommandId()).isEqualTo(c.getCommandId());
    assertThat(pick.getMoves(0).getBindingGeneration()).isEqualTo(c.getBindingGeneration());
  }

  @Test
  void failedNoticeRollsBackCancellationPathAndEpochTogether() {
    var c = player(OWNER, 1);
    save(c);
    var successor = NEXT.toBuilder().setRegionEpoch(2).build();
    var target = new Target(REGION, 2, Optional.of(OWNER), 250);
    db.execute("alter table gs_tick_notice add constraint reject_notice check (false)");
    try {
      assertThatThrownBy(() -> store.install(target, successor, NEXT_TOKEN))
          .isInstanceOfSatisfying(
              DataAccessException.class, e -> assertThat(e.sqlState()).isEqualTo("23514"));
    } finally {
      db.execute("alter table gs_tick_notice drop constraint reject_notice");
    }
    assertThat(regionState()).isEqualTo("CLOSING");
    assertThat(scalar("select count(*) from gs_command_history")).isZero();
    assertThat(scalar("select count(*) from gs_tick_notice")).isZero();
    assertThat(scalar("select broken_path from gs_command_actor")).isZero();
    assertThat(scalar("select places_used from gs_command_session")).isOne();
    assertThat(store.status(step(c)).stored().orElseThrow().state()).isEqualTo(State.WAITING);
    connect().install(target, successor, NEXT_TOKEN);
    assertThat(store.activate(successor, Map.of())).isTrue();
    assertCancelled(c, "EPOCH_CHANGED", 1);
  }

  private PostgresRegionCommands.Resume place(
      ForwardedCommand c, String name, long room, long version) {
    var p = c.getPlayer();
    return store.open(
        OWNER,
        address(c),
        p.getPlayableStateNamespaceId(),
        p.getCharacterId(),
        p.getAccountId(),
        4,
        new Placement(name, room, version, 1));
  }

  private static Input action(ForwardedCommand command, PlayerAction action) {
    var request = RegionIntake.normalize(action);
    return Input.action(
        command.toBuilder()
            .setNormalizedRequest(request)
            .setContentFingerprint(CommandIntake.fingerprint(request))
            .build());
  }

  private static Input say(ForwardedCommand command) {
    return action(
        command,
        PlayerAction.newBuilder().setKind(PlayerAction.Kind.KIND_SAY).setText("hello").build());
  }

  private static PlanMovesResponse mixed(PlanMovesRequest pick) {
    var result = PlanMovesResponse.newBuilder().setTurn(pick.getTurn());
    for (var move : pick.getMovesList()) {
      if (!move.hasAction()) result.addPlans(ROUTE.toBuilder().setMove(move));
      else if (move.getAction().getKind() == PlayerAction.Kind.KIND_GET)
        result.addPlans(PICKUP.toBuilder().setMove(move));
      else {
        var speech = SpeechPlan.newBuilder();
        var line = RegionalLine.newBuilder().setKind("SAY");
        for (var actor : pick.getActorsList()) {
          if (actor.getCharacterId().equals(move.getPlayer().getCharacterId()))
            line.setActor(actor.getName());
          else if (actor.getRoomInstanceId() == move.getPlace().getRoomInstanceId())
            speech.addListeners(actor.getCharacterId());
        }
        result.addPlans(
            MovePlan.newBuilder().setMove(move).setCost(1).setSpeech(speech).setPresentation(line));
      }
    }
    return result.build();
  }

  @Test
  void returningPlayCannotReplaceNewerPlaceAndStaleRouteBlocksItemsUntilReconfirmed() {
    var c = player(OWNER, 4);
    place(c, "Ash", 101, 5);
    save(c);
    var batch = seal(pick(OWNER, 0), false);
    store.finish(OWNER, batch, answers(batch));
    assertThat(place(c, "Ash", 101, 5).room()).isEqualTo(102L);
    assertThat(scalar("select location_version from gs_command_actor")).isEqualTo(6);
    var later = next(c, 2);
    save(later);
    for (int tick = 1; tick < 4; tick++) assertThat(pick(OWNER, tick).getMovesList()).isEmpty();
    var pick = pick(OWNER, 4);
    var onward = plan(pick, false).toBuilder();
    onward
        .getPlansBuilder(0)
        .getRouteBuilder()
        .setFromRoomInstanceId(102)
        .setFromLocationVersion(6)
        .setToRoomInstanceId(103);
    var second = store.seal(pick, onward.build()).orElseThrow();
    var refused = answers(second).orElseThrow();
    store.finish(
        OWNER,
        second,
        Optional.of(
            refused.toBuilder()
                .setAnswers(0, refused.getAnswers(0).toBuilder().setRefusedReason("STALE_ROUTE"))
                .build()));
    store.entityReady(OWNER);
    store.save(
        List.of(action(next(c, 3).toBuilder().setPathNumber(2).build(), GET_LAMP.getAction())));
    assertThat(pick(OWNER, 5).getMovesList()).isEmpty();
    assertThat(scalar("select count(*) from gs_command_history where reason='PLACE_UNCONFIRMED'"))
        .isOne();
    place(c, "Ash", 102, 6);
    var last = next(c, 4).toBuilder().setPathNumber(2).build();
    store.save(List.of(action(last, GET_LAMP.getAction())));
    assertThat(pick(OWNER, 6).getMovesCount()).isOne();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aLateRouteRefusalLeavesANewerConfirmedPlaceAlone(boolean confirmed) {
    var c = player(OWNER, 4);
    place(c, "Ash", 101, 5);
    save(c);
    var batch = seal(pick(OWNER, 0), false);
    if (confirmed) place(c, "Ash", 103, 7);
    var refused = answers(batch).orElseThrow();
    store.finish(
        OWNER,
        batch,
        Optional.of(
            refused.toBuilder()
                .setAnswers(0, refused.getAnswers(0).toBuilder().setRefusedReason("STALE_ROUTE"))
                .build()));
    assertThat(scalar("select count(*) from gs_command_actor where place_stale"))
        .isEqualTo(confirmed ? 0 : 1);
    assertThat(scalar("select room_instance_id from gs_command_actor"))
        .isEqualTo(confirmed ? 103 : 101);
  }

  @Test
  void anActorWithoutAPlaceIsRefusedWithoutStoppingTheRegion() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    place(bryn, "Bryn", 101, 5);
    store.save(List.of(say(ash), say(bryn)));
    assertThat(pick(OWNER, 0).getMovesList())
        .singleElement()
        .satisfies(move -> assertThat(move.getCommandId()).isEqualTo(bryn.getCommandId()));
    assertThat(scalar("select count(*) from gs_command_history where reason='PLACE_UNCONFIRMED'"))
        .isOne();
    assertThat(scalar("select count(*) from gs_command_region where state='STALLED'")).isZero();
  }

  @Test
  void aPlayerWithAStalePlaceNeitherSpeaksNorHearsInTheOldRoomButCanStillTell() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    place(bryn, "Bryn", 101, 5);
    db.execute("update gs_command_actor set place_stale=true where display_name='Ash'");
    store.save(List.of(say(ash), say(bryn)));
    var pick = pick(OWNER, 0);
    assertThat(pick.getMovesList())
        .singleElement()
        .satisfies(move -> assertThat(move.getCommandId()).isEqualTo(bryn.getCommandId()));
    assertThat(pick.getActorsList())
        .singleElement()
        .satisfies(actor -> assertThat(actor.getName()).isEqualTo("Bryn"));
    assertThat(scalar("select count(*) from gs_command_history where reason='PLACE_UNCONFIRMED'"))
        .isOne();
    var sealed = store.seal(pick, mixed(pick)).orElseThrow();
    store.finish(OWNER, sealed, Optional.empty());
    assertThat(store.pending(10).stream().flatMap(n -> n.observers().stream())).isEmpty();

    var tell = PlayerAction.newBuilder().setKind(PlayerAction.Kind.KIND_TELL).setText("hello");
    store.save(
        List.of(
            action(next(ash, 2), tell.setTarget("Bryn").build()),
            action(next(bryn, 2), tell.setTarget("Ash").build())));
    var tells = pick(OWNER, 1);
    assertThat(tells.getMovesCount()).isEqualTo(2);
    assertThat(tells.getActorsList())
        .hasSize(2)
        .allMatch(actor -> actor.getRoomInstanceId() == (actor.getName().equals("Ash") ? 0 : 101));
  }

  @Test
  void unavailableItemsHoldOnlyTheirOwnPlaceOrderAndNeverBreakThePath() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    place(bryn, "Bryn", 101, 5);
    store.save(List.of(action(ash, GET_LAMP.getAction()), step(next(ash, 2)), say(bryn)));
    var pick = pick(OWNER, 0);
    assertThat(pick.getMovesCount()).isOne();
    assertThat(pick.getMoves(0).getAction().getKind()).isEqualTo(PlayerAction.Kind.KIND_SAY);
    store.finish(OWNER, store.seal(pick, mixed(pick)).orElseThrow(), Optional.empty());
    assertThat(scalar("select count(*) from gs_region_command")).isEqualTo(2);
    db.execute("update gs_region_command set accepted_at=now()-interval '6 seconds' where is_item");
    assertThat(pick(OWNER, 1).getMovesCount()).isZero();
    assertThat(scalar("select count(*) from gs_command_history where reason='ITEM_UNAVAILABLE'"))
        .isOne();
    assertThat(scalar("select max(broken_path) from gs_command_actor")).isZero();
    store.entityReady(OWNER);
    store.save(List.of(action(next(bryn, 2), GET_LAMP.getAction())));
    var resumed = pick(OWNER, 2);
    assertThat(resumed.getMovesCount()).isEqualTo(2);
    assertThat(resumed.getMovesList()).anyMatch(m -> !m.hasAction()).anyMatch(m -> m.hasAction());
  }

  @Test
  void anItemCommandStillTimesOutWhenEntitySettlesButItsReadsKeepFailing() {
    var ash = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    store.save(List.of(action(ash, GET_LAMP.getAction()), step(next(ash, 2))));
    for (int attempt = 0; attempt < 3; attempt++) {
      // Entity answers its settlement again, so items look ready, and then the read fails.
      store.entityReady(OWNER);
      if (attempt == 2)
        db.execute(
            "update gs_region_command set accepted_at=now()-interval '6 seconds' where is_item");
      var pick = pick(OWNER, 0);
      assertThat(pick.getMovesList()).singleElement().matches(PickedMove::hasAction);
      var unread =
          PlanMovesResponse.newBuilder()
              .setTurn(pick.getTurn())
              .addPlans(
                  MovePlan.newBuilder()
                      .setMove(pick.getMoves(0))
                      .setCost(1)
                      .setPresentation(RegionalLine.newBuilder().setKind("GET"))
                      .setRefusalReason("ITEM_UNAVAILABLE"))
              .build();
      assertThat(store.seal(pick, unread)).isEmpty();
      assertThat(scalar("select count(*) from gs_command_history")).isZero();
    }
    // The region picks again at once, before Entity is asked again.
    assertThat(pick(OWNER, 0).getMovesList()).isEmpty();
    assertThat(scalar("select count(*) from gs_command_history where reason='ITEM_UNAVAILABLE'"))
        .isOne();
    assertThat(pick(OWNER, 1).getMovesList()).singleElement().matches(move -> !move.hasAction());
  }

  @Test
  void anItemTimeoutWaitsForBusyIntakeWithoutLosingTheNextStep() throws Exception {
    var ash = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    store.save(List.of(action(ash, GET_LAMP.getAction())));
    db.execute("update gs_region_command set accepted_at=now()-interval '6 seconds' where is_item");
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var intake = hold(workers, tx -> admit(tx, step(next(ash, 2))));
      assertThat(pick(OWNER, 0).getMovesList()).isEmpty();
      assertThat(scalar("select count(*) from gs_command_history")).isZero();
      assertThat(intake.commit().getFirst().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
    }
    assertThat(pick(OWNER, 1).getMovesList()).isEmpty();
    assertThat(scalar("select count(*) from gs_command_history where reason='ITEM_UNAVAILABLE'"))
        .isOne();
    assertThat(scalar("select places_used from gs_command_session")).isOne();
    var batch = seal(pick(OWNER, 2), false);
    store.finish(OWNER, batch, answers(batch));
    assertThat(scalar("select places_used from gs_command_session")).isZero();
  }

  @Test
  void sealedExaminationKeepsItsPrivateReplyThroughLogoutAndFinishReplay() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    place(bryn, "Bryn", 101, 5);
    store.entityReady(OWNER);
    assertThatThrownBy(() ->
            RegionIntake.normalize(
                PlayerAction.newBuilder()
                    .setKind(PlayerAction.Kind.KIND_CREATE)
                    .setItem("coin")
                    .setQuantity(6)
                    .build()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid player action");
    var action =
        PlayerAction.newBuilder().setKind(PlayerAction.Kind.KIND_EXAMINE).setItem("gauge").build();
    store.save(List.of(action(ash, action), step(next(ash, 2))));
    var picked = pick(OWNER, 0);
    assertThat(picked.getMovesList()).singleElement().matches(PickedMove::hasAction);
    var plan =
        PlanMovesResponse.newBuilder()
            .setTurn(picked.getTurn())
            .addPlans(
                MovePlan.newBuilder()
                    .setMove(picked.getMoves(0))
                    .setCost(1)
                    .setPresentation(RegionalLine.newBuilder().setKind("EXAMINE"))
                    .setItem(
                        net.firedevops.firemud.entitymanagement.v1.ItemMutation.newBuilder()
                            .setExaminePlayer("")))
            .build();
    var sealed = store.seal(picked, plan).orElseThrow();
    var subset = sealed.entity().orElseThrow();
    var member = subset.getMembers(0);
    store.end(address(ash), EndReason.LOGOUT);
    var answer =
        ItemBatchAnswers.newBuilder()
            .setBatchId(sealed.id())
            .setDigest(subset.getDigest())
            .addAnswers(
                ItemAnswer.newBuilder()
                    .setOrdinal(member.getOrdinal())
                    .setCommandId(ash.getCommandId())
                    .setEffectId(member.getEffectId())
                    .setExamination("The gauge has a crack."))
            .build();
    var nextOwner = installNext(connect(), sealed);
    var finish = connect().finishItems(nextOwner, sealed, Optional.empty(), answer);
    assertThat(finish).singleElement().matches(outcome -> outcome.state() == State.APPLIED);
    assertThat(connect().finishItems(nextOwner, sealed, Optional.empty(), answer))
        .isEqualTo(finish);
    var notices = store.pending(20);
    assertThat(
            notices.stream()
                .flatMap(notice -> notice.results().stream())
                .filter(result -> result.commandId().equals(ash.getCommandId())))
        .singleElement()
        .satisfies(
            result -> {
              assertThat(result.address()).contains(address(ash));
              assertThat(result.line().orElseThrow().getText()).isEqualTo("The gauge has a crack.");
            });
    assertThat(notices.stream().flatMap(notice -> notice.observers().stream()))
        .noneMatch(
            line ->
                line.line().getKind().equals("EXAMINE")
                    && line.recipients().contains(address(bryn)));
  }

  @Test
  void mixedBatchRecoversExactSubsetsAcrossMissingAnswersAndLostFinish() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    var other = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    place(bryn, "Bryn", 101, 5);
    place(other, "Speaker", 101, 5);
    store.entityReady(OWNER);
    store.save(List.of(step(ash), action(bryn, GET_LAMP.getAction()), say(other)));
    var pick = pick(OWNER, 0);
    var sealed = store.seal(pick, mixed(pick)).orElseThrow();
    var entity = itemAnswers(sealed);
    var recovery = connect();
    var next = installNext(recovery, sealed);
    assertThatThrownBy(() -> recovery.finish(next, sealed, answers(sealed)))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> recovery.finishItems(next, sealed, Optional.empty(), entity))
        .isInstanceOf(RuntimeException.class);
    assertThat(scalar("select count(*) from gs_command_history")).isZero();
    var outcomes = recovery.finishItems(next, sealed, answers(sealed), entity);
    assertThat(outcomes).hasSize(3).allMatch(o -> o.state() == State.APPLIED);
    assertThat(connect().finishItems(next, sealed, answers(sealed), entity)).isEqualTo(outcomes);
    assertThat(scalar("select count(*) from gs_command_history where effect_id is null and speech"))
        .isOne();
    assertThat(
            scalar(
                "select count(*) from gs_command_region where entity_work_tick=0 and"
                    + " world_work_tick=0"))
        .isOne();
    assertThat(
            scalar(
                "select count(*) from gs_command_batch where world_manifest is null and"
                    + " entity_manifest is null"))
        .isOne();
    assertThat(scalar("select count(*) from gs_tick_notice")).isOne();
    assertThat(scalar("select count(*) from gs_region_command")).isZero();
  }

  private static ItemBatchAnswers itemAnswers(Sealed sealed) {
    var subset = sealed.entity().orElseThrow();
    var result =
        ItemBatchAnswers.newBuilder().setBatchId(sealed.id()).setDigest(subset.getDigest());
    for (var member : subset.getMembersList()) {
      result.addAnswers(
          ItemAnswer.newBuilder()
              .setOrdinal(member.getOrdinal())
              .setCommandId(member.getMove().getCommandId())
              .setEffectId(member.getEffectId())
              .setApplied(Empty.getDefaultInstance()));
    }
    return result.build();
  }

  @Test
  void oneHundredSpeakersStoreOneHundredLinesAndExpireOnlyTheAudience() throws Exception {
    var inputs = new ArrayList<Input>();
    for (int i = 0; i < 100; i++) {
      var c = player(OWNER, 4);
      place(c, "Ash" + i, 101, 5);
      inputs.add(say(c));
    }
    store.save(inputs);
    var pick = pick(OWNER, 0);
    assertThat(pick.getActorsCount()).isEqualTo(100);
    var sealed = store.seal(pick, mixed(pick)).orElseThrow();
    assertThat(sealed.entity()).isEmpty();
    store.finish(OWNER, sealed, Optional.empty());
    var payload =
        TickNoticePayload.parseFrom(
            db.fetchSingle("select payload from gs_tick_notice").get(0, byte[].class));
    assertThat(payload.getConnectionsCount()).isEqualTo(100);
    assertThat(payload.getEntriesList())
        .hasSize(100)
        .allMatch(e -> e.hasLineIndex() && !e.hasLine());
    assertThat(payload.getObserversList()).hasSize(100).allMatch(e -> e.getRecipientsCount() == 99);
    db.execute("update gs_tick_notice set created_at=now()-interval '11 seconds'");
    var stale = store.pending(1).iterator().next();
    assertThat(stale.observers()).isEmpty();
    assertThat(stale.results())
        .hasSize(100)
        .allMatch(e -> e.line().orElseThrow().getText().equals("hello"));
  }

  /** Nobody of that name, or too many listeners: the words go nowhere and the region goes on. */
  @ParameterizedTest
  @EnumSource(
      value = PlayerAction.Kind.class,
      names = {"KIND_SAY", "KIND_WHISPER", "KIND_TELL"})
  void refusedSpeechAnswersOnlyItsSpeaker(PlayerAction.Kind kind) {
    var ash = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    place(player(OWNER, 4), "Bryn", 101, 5);
    store.save(
        List.of(
            action(
                ash,
                PlayerAction.newBuilder()
                    .setKind(kind)
                    .setTarget(kind == PlayerAction.Kind.KIND_SAY ? "" : "nobody")
                    .setText("hello")
                    .build())));
    var pick = pick(OWNER, 0);
    var plan =
        PlanMovesResponse.newBuilder()
            .setTurn(pick.getTurn())
            .addPlans(
                MovePlan.newBuilder()
                    .setMove(pick.getMoves(0))
                    .setCost(1)
                    .setRefusalReason("NO_LOCAL_PERSON")
                    .setPresentation(
                        RegionalLine.newBuilder().setKind(commandName(kind)).setActor("Ash")))
            .build();
    store.finish(OWNER, store.seal(pick, plan).orElseThrow(), Optional.empty());
    assertThat(
            scalar(
                "select count(*) from gs_command_history where state='REFUSED'"
                    + " and reason='NO_LOCAL_PERSON'"))
        .isOne();
    var notice = store.pending(1).iterator().next();
    assertThat(notice.results().getFirst().address()).contains(address(ash));
    assertThat(notice.observers()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aTellKeepsTheListenersOriginalAddressAcrossRecovery(boolean transfer) {
    var other = OWNER.toBuilder().setRegion(REGION.toBuilder().setRegionId(uuid())).build();
    activate(other);
    var ash = player(OWNER, 4);
    place(ash, "Ash", 105, 5);
    var walker = player(OWNER, 4);
    place(walker, "Walker", 101, 5);
    var bryn = player(other, 4);
    var p = bryn.getPlayer();
    store.open(
        other,
        address(bryn),
        p.getPlayableStateNamespaceId(),
        p.getCharacterId(),
        p.getAccountId(),
        4,
        new Placement("Bryn", 900, 5, 1));
    store.save(
        List.of(
            step(walker),
            action(
                ash,
                PlayerAction.newBuilder()
                    .setKind(PlayerAction.Kind.KIND_TELL)
                    .setTarget("bryn")
                    .setText("hello")
                    .build())));
    var pick = pick(OWNER, 0);
    assertThat(pick.getActorsCount()).isEqualTo(3);
    var plans = PlanMovesResponse.newBuilder().setTurn(pick.getTurn());
    for (var move : pick.getMovesList()) {
      if (!move.hasAction()) plans.addPlans(ROUTE.toBuilder().setMove(move));
      else
        plans.addPlans(
            MovePlan.newBuilder()
                .setMove(move)
                .setCost(1)
                .setSpeech(SpeechPlan.newBuilder().addListeners(p.getCharacterId()))
                .setPresentation(
                    RegionalLine.newBuilder().setKind("TELL").setActor("Ash").setTarget("Bryn")));
    }
    var sealed = store.seal(pick, plans.build()).orElseThrow();
    assertThat(sealed.world()).isPresent();
    if (transfer) {
      store.closeForTransfer(other, address(bryn));
      var replacement =
          next(bryn, 1).toBuilder()
              .setBindingGeneration("2")
              .setFrontEndGeneration(2)
              .setPlayer(p.toBuilder().setSessionId(uuid()))
              .build();
      store.open(
          other,
          address(replacement),
          p.getPlayableStateNamespaceId(),
          p.getCharacterId(),
          p.getAccountId(),
          4,
          new Placement("Bryn", 900, 5, 1));
    }
    var recovery = connect();
    var writer = installNext(recovery, sealed);
    recovery.finish(writer, sealed, answers(sealed));
    var notice = recovery.pending(1).iterator().next();
    assertThat(notice.results())
        .anySatisfy(result -> assertThat(result.address()).contains(address(ash)));
    if (transfer) assertThat(notice.observers()).isEmpty();
    else
      assertThat(notice.observers())
          .singleElement()
          .satisfies(line -> assertThat(line.recipients()).containsExactly(address(bryn)));
  }

  @Test
  void anOlderNoticeCommittedBehindTheCursorIsStillDeliveredInOrder() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    place(bryn, "Bryn", 101, 5);
    store.save(List.of(say(ash)));
    var pick = pick(OWNER, 0);
    store.finish(OWNER, store.seal(pick, mixed(pick)).orElseThrow(), Optional.empty());
    var read = store.pending(10);
    assertThat(read).hasSize(1);
    var older = "00000000-0000-7000-8000-000000000001";
    var newer = "ffffffff-ffff-7fff-bfff-ffffffffffff";
    for (var id : List.of(older, newer))
      db.execute(
          """
          insert into gs_tick_notice(notice_id,tenant_id,game_instance_id,region_id,region_epoch,tick_id,
              recipient_kind,recipient,created_at,payload)
          select ?::uuid,tenant_id,game_instance_id,region_id,region_epoch,tick_id,
              recipient_kind,recipient,created_at,payload from gs_tick_notice where notice_id=?::uuid
          """,
          id,
          read.iterator().next().id());

    assertThat(store.pending(10).stream().map(notice -> notice.id()))
        .containsExactly(older, read.iterator().next().id(), newer);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void sealedListenersHearALeavingSpeakerThroughANewCrowd(boolean crowdArrivesBeforeSeal) {
    var speaker = player(OWNER, 4);
    place(speaker, "Speaker", 101, 5);
    var listeners = new ArrayList<ForwardedCommand>();
    for (int i = 0; i < 99; i++) {
      var c = player(OWNER, 4);
      place(c, "Local" + i, 101, 5);
      listeners.add(c);
    }
    store.save(List.of(say(speaker)));
    var pick = pick(OWNER, 0);
    // Enough newcomers that the first 101 people by ID leave some of the listeners out.
    Runnable crowd =
        () -> {
          for (int i = 0; i < 60; i++) place(player(OWNER, 4), "New" + i, 101, 5);
        };
    if (crowdArrivesBeforeSeal) crowd.run();
    var sealed = store.seal(pick, mixed(pick)).orElseThrow();
    if (!crowdArrivesBeforeSeal) crowd.run();
    store.end(address(speaker), EndReason.DISCONNECTED);
    var gone = listeners.removeFirst();
    store.end(address(gone), EndReason.DISCONNECTED);

    store.finish(OWNER, sealed, Optional.empty());

    var heard = store.pending(10).stream().flatMap(n -> n.observers().stream()).toList();
    assertThat(heard)
        .singleElement()
        .satisfies(line -> {
          assertThat(line.line().getActor()).isEqualTo("Speaker");
          assertThat(line.line().getText()).isEqualTo("hello");
          assertThat(line.recipients())
              .containsExactlyInAnyOrderElementsOf(
                  listeners.stream().map(c -> address(c)).toList());
        });
  }

  @Test
  void savedSpeechKeepsItsSpeakersNameAfterTheyDisconnect() {
    var speaker = player(OWNER, 4);
    var listener = player(OWNER, 4);
    place(speaker, "Speaker", 101, 5);
    place(listener, "Listener", 101, 5);
    store.save(List.of(say(speaker)));
    store.end(address(speaker), EndReason.DISCONNECTED);

    var pick = pick(OWNER, 0);
    assertThat(pick.getActorsList())
        .singleElement()
        .satisfies(actor -> assertThat(actor.getName()).isEqualTo("Listener"));
    var sealed = store.seal(pick, mixed(pick)).orElseThrow();
    store.finish(OWNER, sealed, Optional.empty());

    assertThat(store.pending(10).stream().flatMap(n -> n.observers().stream()))
        .singleElement()
        .satisfies(line -> {
          assertThat(line.line().getActor()).isEqualTo("Speaker");
          assertThat(line.line().getText()).isEqualTo("hello");
          assertThat(line.recipients()).containsExactly(address(listener));
        });
  }

  /** The lookup for a TELL and the planner must agree on which spellings are one name. */
  @ParameterizedTest
  @CsvSource({"Iris,iRIS", "Iris,ırıs", "Iris,İris", "Éowyn,éOWYN", "Straße,STRASSE", "Kai,Kai"})
  void theNameLookupAndThePlannerFoldNamesAlike(String name, String typed) {
    var speaker = player(OWNER, 4);
    place(speaker, "Speaker", 101, 5);
    var far = player(OWNER, 4);
    place(far, name, 900, 5);
    store.save(
        List.of(
            action(
                speaker,
                PlayerAction.newBuilder()
                    .setKind(PlayerAction.Kind.KIND_TELL)
                    .setTarget(typed)
                    .setText("hello")
                    .build())));
    boolean found =
        pick(OWNER, 0).getActorsList().stream().anyMatch(actor -> actor.getName().equals(name));
    assertThat(found).isEqualTo(RegionalWords.sameName(name, typed));
  }

  @ParameterizedTest
  @CsvSource({"101,99", "102,0"})
  void crowdLimitUsesEveryoneLeftAfterTwoEarlyRowsDepartAndOneArrives(int initial, int listeners) {
    var entrant = player(OWNER, 4);
    place(entrant, "Entrant", 101, 5);
    var occupants = new ArrayList<ForwardedCommand>();
    for (int i = 0; i < initial; i++) {
      var actor = player(OWNER, 4);
      place(actor, "Local" + i, 102, 5);
      occupants.add(actor);
    }
    // PostgreSQL orders UUIDs by unsigned bytes, the same as their canonical text.
    occupants.sort(java.util.Comparator.comparing(c -> c.getPlayer().getCharacterId()));
    store.save(List.of(step(entrant), step(occupants.get(0)), step(occupants.get(1))));
    var pick = pick(OWNER, 0);
    assertThat(pick.getMovesCount()).isEqualTo(3);
    var plans = PlanMovesResponse.newBuilder().setTurn(pick.getTurn());
    for (var move : pick.getMovesList()) {
      var route = ROUTE.toBuilder().setMove(move);
      if (!move.getCommandId().equals(entrant.getCommandId()))
        route.getRouteBuilder().setFromRoomInstanceId(102).setToRoomInstanceId(103);
      plans.addPlans(route);
    }
    var sealed = store.seal(pick, plans.build()).orElseThrow();
    store.finish(OWNER, sealed, answers(sealed));
    var heard =
        store.pending(10).stream()
            .flatMap(notice -> notice.observers().stream())
            .filter(line ->
                line.line().getActor().equals("Entrant") && line.line().getKind().equals("ARRIVE"))
            .flatMap(line -> line.recipients().stream())
            .toList();
    assertThat(heard).hasSize(listeners).doesNotHaveDuplicates();
  }

  /** Work that has run but not committed, so it still holds its locks. */
  private record Held<T>(Future<T> result, CountDownLatch release) {
    T commit() throws Exception {
      release.countDown();
      return result.get(10, TimeUnit.SECONDS);
    }
  }

  private static <T> Held<T> hold(ExecutorService workers, Function<DSLContext, T> work)
      throws Exception {
    var ready = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var result =
        workers.submit(() ->
            CommandSql.transaction(
                db,
                tx -> {
                  T value = work.apply(tx);
                  ready.countDown();
                  try {
                    assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                  } catch (InterruptedException interrupted) {
                    throw new IllegalStateException(interrupted);
                  }
                  return value;
                }));
    if (!ready.await(10, TimeUnit.SECONDS)) result.get(1, TimeUnit.SECONDS);
    return new Held<>(result, release);
  }

  /** Starts work and returns once PostgreSQL reports that it is waiting for a lock. */
  private static <T> Future<T> blocked(ExecutorService workers, Function<DSLContext, T> work)
      throws Exception {
    var result =
        workers.submit(() ->
            CommandSql.transaction(
                db,
                tx -> {
                  tx.execute("set local lock_timeout='10s'");
                  tx.execute("set local statement_timeout='10s'");
                  return work.apply(tx);
                }));
    return awaitLockWait(result);
  }

  /** Observes an already-started worker's lock wait before the holding transaction commits. */
  private static <T> Future<T> awaitLockWait(Future<T> result) throws Exception {
    for (int attempt = 0; attempt < 500; attempt++) {
      if (db.fetchSingle("select count(*) from pg_stat_activity where wait_event_type='Lock'")
              .get(0, Integer.class)
          > 0) return result;
      assertThat(result.isDone()).as("work finished without waiting").isFalse();
      Thread.sleep(10);
    }
    throw new AssertionError("Work never waited for a lock");
  }

  private static List<Optional<RegionIntake.Reply>> admit(DSLContext tx, Input... inputs) {
    return CommandAdmission.save(tx, List.of(inputs), Duration.ofSeconds(5));
  }

  private static void assertLockTimeout(ThrowingCallable work) {
    assertThatThrownBy(work)
        .isInstanceOfSatisfying(
            DataAccessException.class, busy -> assertThat(busy.sqlState()).isEqualTo("55P03"));
  }

  @Test
  void aTickIsPickedWhileIntakeIsSavingAndTheNextTickTakesTheCommandOnce() throws Exception {
    var first = player(OWNER, 1);
    var second = player(OWNER, 1);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var intake = hold(workers, tx -> admit(tx, step(first)));
      // The clock closes tick 0 with nothing to do, and other typing is still saved.
      assertThat(pick(OWNER, 0).getMovesList()).isEmpty();
      assertThat(save(second).decision()).isEqualTo(Admission.ACCEPT);
      var moving = pick(OWNER, 1);
      assertThat(moving.getMovesList())
          .extracting(PickedMove::getCommandId)
          .containsExactly(second.getCommandId());
      var batch = seal(moving, false);
      store.finish(OWNER, batch, answers(batch));
      assertThat(intake.commit().getFirst().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
    }
    var late = pick(OWNER, 2);
    assertThat(late.getMovesList())
        .extracting(PickedMove::getCommandId)
        .containsExactly(first.getCommandId());
    var batch = seal(late, false);
    store.finish(OWNER, batch, answers(batch));
    assertThat(save(first).stored().orElseThrow().state()).isEqualTo(State.APPLIED);
    assertThat(pick(OWNER, 3).getMovesList()).isEmpty();
    assertThat(
            db.fetch("select command_id::text,tick_id from gs_command_history")
                .intoMap(r -> r.get(0, String.class), r -> r.get(1, Long.class)))
        .isEqualTo(Map.of(second.getCommandId(), 1L, first.getCommandId(), 2L));
  }

  private static final RegionOwner NEXT =
      OWNER.toBuilder().setExecutorFence("next").setOwnerCount(2).build();
  private static final Target TAKEOVER =
      new Target(REGION, OWNER.getRegionEpoch(), Optional.of(OWNER), 250);
  private static final String NEXT_TOKEN = "b".repeat(64);

  private static String regionState() {
    return db.fetchSingle("select state from gs_command_region").get(0, String.class);
  }

  @Test
  void anOwnerChangeWaitsForIntakeAndTicksAndShutsOutBoth() throws Exception {
    var c = player(OWNER, 2);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var intake = hold(workers, tx -> admit(tx, step(c)));
      assertLockTimeout(
          () -> CommandSql.transaction(db, tx -> CommandSql.lockForOwnerChange(tx, OWNER)));
      // A tick commits a new version of the region row. The intake must still guard that one.
      assertThat(pick(OWNER, 0).getMovesList()).isEmpty();
      assertLockTimeout(
          () -> CommandSql.transaction(db, tx -> CommandSql.lockForOwnerChange(tx, OWNER)));
      intake.commit();

      var tick = hold(workers, tx -> CommandSql.lockForWork(tx, OWNER));
      assertLockTimeout(() -> store.install(TAKEOVER, NEXT, NEXT_TOKEN));
      assertThat(save(next(c, 2)).decision()).isEqualTo(Admission.ACCEPT);
      tick.commit();

      var picked = pick(OWNER, 1);
      assertThat(picked.getMovesCount()).isOne();
      var change = hold(workers, tx -> CommandSql.lockForOwnerChange(tx, OWNER));
      assertThat(store.save(List.of(step(next(c, 3))))).containsExactly(Optional.empty());
      assertThat(store.pickOrAdvance(List.of(turn(OWNER, 1)), BUDGET)).isEmpty();
      assertLockTimeout(() -> store.seal(picked, plan(picked, false)));
      change.commit();

      assertThat(store.install(TAKEOVER, NEXT, NEXT_TOKEN).lastTick()).isZero();
      assertThatThrownBy(() -> store.seal(picked, plan(picked, false)))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThat(store.pickOrAdvance(List.of(turn(OWNER, 1)), BUDGET)).isEmpty();
    assertThat(save(next(c, 3)).decision()).isEqualTo(Admission.NOT_OWNER);
    // Both commands saved under the old owner reach the new one.
    assertThat(store.activate(NEXT, Map.of(address(c), Disposition.KEEP))).isTrue();
    assertThat(pick(NEXT, 1).getMovesList())
        .extracting(PickedMove::getCommandId)
        .containsExactly(c.getCommandId());
    assertThat(scalar("select count(*) from gs_region_command where state='WAITING'")).isEqualTo(2);
  }

  @Test
  void anInstallationThatStopsAfterClosingIntakeCanBeStartedAgain() throws Exception {
    var c = player(OWNER, 2);
    save(c);
    var batch = seal(pick(OWNER, 0), false);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var intake = hold(workers, tx -> admit(tx, step(next(c, 2))));
      // Intake is closed at once, but the change itself still waits for the save under way.
      assertLockTimeout(() -> store.install(TAKEOVER, NEXT, NEXT_TOKEN));
      assertThat(regionState()).isEqualTo("CLOSING");
      assertThat(save(player(OWNER, 1, false)).decision()).isEqualTo(Admission.NOT_OWNER);
      assertThat(intake.commit().getFirst().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
    }
    // Nobody counts as installed. The old owner is still the one to succeed.
    assertThat(store.active(OWNER, TOKEN, "commands")).isFalse();
    assertThat(store.active(NEXT, NEXT_TOKEN, "commands")).isFalse();
    var found = connect().targets().iterator().next();
    assertThat(found.prior()).contains(OWNER);
    var installed = store.install(found, NEXT, NEXT_TOKEN);
    assertThat(installed.open()).contains(batch);
    // Repeating the installation after a lost reply returns the same result.
    assertThat(store.install(found, NEXT, NEXT_TOKEN)).isEqualTo(installed);
    assertThat(store.finish(NEXT, batch, answers(batch)).getFirst().state())
        .isEqualTo(State.APPLIED);
    assertThat(store.activate(NEXT, Map.of(address(c), Disposition.KEEP))).isTrue();
    assertThat(scalar("select count(*) from gs_region_command where state='WAITING'")).isOne();
  }

  @Test
  void aReturningHolderContinuesTheOriginalPathAfterSilence() {
    var north = player(OWNER, 2);
    var east =
        next(SECOND, 2).toBuilder().setPlayer(north.getPlayer()).setExpectedOwner(NEXT).build();
    assertThat(save(north).decision()).isEqualTo(Admission.ACCEPT);
    store.install(TAKEOVER, NEXT, NEXT_TOKEN);
    var holder = store.waiting(NEXT).getFirst();
    var decision =
        CommandTransitions.waitingAfterHandoff(
            holder.holder(),
            Optional.of(holder.holder()),
            HolderEvidence.NO_REPLY,
            Duration.ofSeconds(50));
    assertThat(decision).isEqualTo(Disposition.KEEP);
    assertThat(store.activate(NEXT, Map.of(holder, decision))).isTrue();

    assertThat(save(east).decision()).isEqualTo(Admission.ACCEPT);
    assertThat(scalar("select count(*) from gs_region_command")).isEqualTo(2);
    assertThat(scalar("select broken_path from gs_command_actor")).isZero();
    assertThat(store.pending(1)).isEmpty();
    assertThat(pick(NEXT, 0).getMoves(0).getCommandId()).isEqualTo(north.getCommandId());
  }

  @Test
  void repeatingAnInstallationNeverClosesAWorkingRegion() {
    var c = player(OWNER, 2);
    store.install(TAKEOVER, NEXT, NEXT_TOKEN);
    assertThat(store.activate(NEXT, Map.of())).isTrue();
    // The first reply was lost, or a late repeat arrives after the region opened.
    assertThat(store.install(TAKEOVER, NEXT, NEXT_TOKEN).lastTick()).isEqualTo(-1);
    assertThat(regionState()).isEqualTo("ACTIVE");
    assertThatThrownBy(() -> store.install(TAKEOVER, NEXT, "c".repeat(64)))
        .isInstanceOf(IllegalStateException.class);
    var elsewhere =
        new PostgresRegionCommands(db, "another-server", List::of, Duration.ofSeconds(5));
    assertThatThrownBy(() -> elsewhere.install(TAKEOVER, NEXT, NEXT_TOKEN))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionState()).isEqualTo("ACTIVE");
    assertThat(save(c.toBuilder().setExpectedOwner(NEXT).build()).decision())
        .isEqualTo(Admission.ACCEPT);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theOldOwnerCannotReopenARegionThatASuccessorHasClosed(boolean opened) throws Exception {
    var c = player(OWNER, 2);
    save(c);
    var keep = Map.of(address(c), Disposition.KEEP);
    if (!opened) db.execute("update gs_command_region set state='SETTLING'");
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var busy = hold(workers, tx -> tx.fetch("select from gs_command_region for key share"));
      assertLockTimeout(() -> store.install(TAKEOVER, NEXT, NEXT_TOKEN));
      busy.commit();
    }
    // The old owner checked its lease before losing it, and only now asks PostgreSQL.
    assertThatThrownBy(() -> store.activate(OWNER, keep)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> store.install(target(OWNER), OWNER, TOKEN))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionState()).isEqualTo("CLOSING");
    assertThat(save(next(c, 2)).decision()).isEqualTo(Admission.NOT_OWNER);
    // If that successor died, a restarted server still finds the region and any later one opens it.
    var found = connect().targets().iterator().next();
    assertThat(found.prior()).contains(OWNER);
    assertThat(connect().targets()).singleElement().matches(Target::closing);
    var third = NEXT.toBuilder().setExecutorFence("third").build();
    store.install(found, third, NEXT_TOKEN);
    assertThat(connect().targets()).singleElement().matches(t -> !t.closing());
    assertThat(store.activate(third, keep)).isTrue();
    assertThat(pick(third, 0).getMovesCount()).isOne();
  }

  @Test
  void aRefusedInstallationLeavesIntakeOpen() {
    var c = player(OWNER, 2);
    var stale = new Target(REGION, OWNER.getRegionEpoch(), Optional.of(NEXT), 250);
    var third = NEXT.toBuilder().setExecutorFence("third").setOwnerCount(3).build();
    assertThatThrownBy(() -> store.install(stale, third, NEXT_TOKEN))
        .isInstanceOf(IllegalStateException.class);
    assertThat(regionState()).isEqualTo("ACTIVE");
    assertThat(save(c).decision()).isEqualTo(Admission.ACCEPT);
  }

  private Admission typeDuringHandoff(ForwardedCommand command) {
    return CommandSql.transaction(
        db,
        tx -> {
          // A skipped lock during handoff also means the holder must retry.
          var decision =
              admit(tx, step(command))
                  .getFirst()
                  .map(RegionIntake.Reply::decision)
                  .orElse(Admission.NOT_OWNER);
          // Overlap the saves so one writer always holds a lock until intake closes.
          if (decision != Admission.NOT_OWNER) tx.fetch("select pg_sleep(0.05)");
          return decision;
        });
  }

  @Test
  void anOwnerChangeFinishesWithinASecondWhileTypingNeverPauses() throws Exception {
    var players = IntStream.range(0, 8).mapToObj(i -> player(OWNER, 1)).toList();
    var typing = new java.util.concurrent.atomic.AtomicBoolean(true);
    var firstSaves = new CountDownLatch(players.size());
    var accepted = new AtomicInteger();
    var refused = new AtomicInteger();
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var writers =
          players.stream()
              .map(c ->
                  workers.submit(() -> {
                    boolean saved = false;
                    while (typing.get()) {
                      var decision = typeDuringHandoff(c);
                      if (decision == Admission.NOT_OWNER) {
                        refused.incrementAndGet();
                        continue;
                      }
                      assertThat(decision).isEqualTo(saved ? Admission.REPEATED : Admission.ACCEPT);
                      if (!saved) {
                        saved = true;
                        firstSaves.countDown();
                      }
                      accepted.incrementAndGet();
                    }
                    return null;
                  }))
              .toList();
      try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (accepted.get() < 40 || firstSaves.getCount() > 0) {
          for (var writer : writers) if (writer.isDone()) writer.get();
          assertThat(System.nanoTime())
              .as(
                  "Warmup with %d saves and %d players still waiting",
                  accepted.get(), firstSaves.getCount())
              .isLessThan(deadline);
          Thread.sleep(5);
        }
        long start = System.nanoTime();
        store.install(TAKEOVER, NEXT, NEXT_TOKEN);
        assertThat(store.waiting(NEXT)).hasSize(8);
        var keep = new HashMap<Address, Disposition>();
        for (var c : players) keep.put(address(c), Disposition.KEEP);
        assertThat(store.activate(NEXT, keep)).isTrue();
        assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(1));
        // The change can finish before any writer tries again. Let one meet the new owner.
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (refused.get() == 0) {
          for (var writer : writers) if (writer.isDone()) writer.get();
          assertThat(System.nanoTime()).as("No save was refused").isLessThan(deadline);
          Thread.sleep(5);
        }
      } finally {
        typing.set(false);
      }
      for (var writer : writers) writer.get(10, TimeUnit.SECONDS);
    }
    assertThat(refused.get()).isPositive();
    assertThat(pick(NEXT, 0).getMovesCount()).isEqualTo(8);
  }

  @Test
  void aStepSavedDuringAFinishIsPacedByIt() throws Exception {
    var c = player(OWNER, 2);
    save(c);
    var batch = seal(pick(OWNER, 0), false);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var intake = hold(workers, tx -> admit(tx, step(next(c, 2))));
      var finish =
          blocked(
              workers,
              tx -> RegionBatch.finish(tx, OWNER, batch, answers(batch), Optional.empty()));
      intake.commit();
      assertThat(finish.get(10, TimeUnit.SECONDS).getFirst().state()).isEqualTo(State.APPLIED);
    }
    assertThat(scalar("select first_tick from gs_region_command")).isEqualTo(4);
    assertThat(scalar("select places_used from gs_command_session")).isOne();
  }

  @Test
  void aStepSavedDuringARefusedFinishOrAPathBreakIsDroppedByIt() throws Exception {
    var c = player(OWNER, 2);
    save(c);
    var batch = seal(pick(OWNER, 0), true);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var intake = hold(workers, tx -> admit(tx, step(next(c, 2))));
      var finish =
          blocked(
              workers,
              tx -> RegionBatch.finish(tx, OWNER, batch, Optional.empty(), Optional.empty()));
      intake.commit();
      assertThat(finish.get(10, TimeUnit.SECONDS).getFirst().state()).isEqualTo(State.REFUSED);
      assertThat(
              scalar("select count(*) from gs_command_history where reason='EARLIER_STEP_FAILED'"))
          .isOne();

      var later =
          hold(workers, tx -> admit(tx, step(next(c, 3).toBuilder().setPathNumber(2).build())));
      var player = c.getPlayer();
      var broken =
          workers.submit(() -> {
            store.breakPath(
                OWNER, player.getPlayableStateNamespaceId(), player.getCharacterId(), 2);
            return true;
          });
      awaitLockWait(broken);
      assertThat(broken.isDone()).isFalse();
      later.commit();
      assertThat(broken.get(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(scalar("select count(*) from gs_command_history where reason='PATH_BROKEN'"))
        .isOne();
    assertThat(scalar("select count(*) from gs_region_command")).isZero();
    assertThat(scalar("select places_used from gs_command_session")).isZero();
  }

  @Test
  void aPathBreakTakesTheSessionBeforeTheActorAsIntakeDoes() throws Exception {
    var c = player(OWNER, 2);
    save(c);
    var player = c.getPlayer();
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var session =
          hold(workers, tx -> tx.fetch("select 1 from gs_command_session for update").size());
      var broken =
          workers.submit(() -> {
            for (int attempt = 0; attempt < 2; attempt++)
              assertLockTimeout(() ->
                  store.breakPath(
                      OWNER, player.getPlayableStateNamespaceId(), player.getCharacterId(), 1));
          });
      // Holding the actor while waiting for the session would deadlock with intake.
      while (!broken.isDone())
        assertThat(db.fetch("select 1 from gs_command_actor for update skip locked")).hasSize(1);
      broken.get();
      session.commit();
    }
    store.breakPath(OWNER, player.getPlayableStateNamespaceId(), player.getCharacterId(), 1);
    assertThat(scalar("select places_used from gs_command_session")).isZero();
  }

  @Test
  void aCommandBeingReplacedIsEitherSealedOrReplacedAndNeverBoth() throws Exception {
    var c = player(OWNER, 1);
    var old = new Input(c, Kind.STEP, "walk", 0, 1, 0, 1000);
    var newer = new Input(next(c, 2), Kind.STEP, "walk", 0, 1, 0, 1000);
    store.save(List.of(old));
    var stale = pick(OWNER, 0);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var intake = hold(workers, tx -> admit(tx, newer));
      var seal = blocked(workers, tx -> RegionBatch.seal(tx, stale, plan(stale, false)));
      assertThat(intake.commit().getFirst().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
      assertThat(seal.get(10, TimeUnit.SECONDS)).isEmpty();
      assertThat(scalar("select count(*) from gs_command_history where reason='REPLACED'")).isOne();

      var fresh = pick(OWNER, 0);
      assertThat(fresh.getMoves(0).getCommandId()).isEqualTo(newer.command().getCommandId());
      var sealing = hold(workers, tx -> RegionBatch.seal(tx, fresh, plan(fresh, false)));
      var third = new Input(next(c, 3), Kind.STEP, "walk", 0, 1, 0, 1000);
      var saving = blocked(workers, tx -> admit(tx, third));
      var batch = sealing.commit().orElseThrow();
      // The sealed command keeps the only place.
      assertThat(saving.get(10, TimeUnit.SECONDS).getFirst().orElseThrow().decision())
          .isEqualTo(Admission.NO_PLACE);
      store.finish(OWNER, batch, answers(batch));
    }
    assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(2);
    assertThat(scalar("select count(*) from gs_command_history where state='APPLIED'")).isOne();
  }

  @Test
  void steadyTypingNeitherStopsTheClockNorLosesOrRepeatsACommand() throws Exception {
    var other = OWNER.toBuilder().setRegion(REGION.toBuilder().setRegionId(uuid())).build();
    activate(other);
    var owners = List.of(OWNER, other);
    int perRegion = 30;
    int each = 8;
    var players = new ArrayList<ForwardedCommand>();
    for (var owner : owners) for (int i = 0; i < perRegion; i++) players.add(player(owner, each));
    record Typed(String actor, int sequence) {}
    var typed = new ConcurrentHashMap<String, Typed>();
    var unexpected = new ConcurrentLinkedQueue<Throwable>();
    var writers = new CountDownLatch(4);
    long quiet = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    long lastTick = -1;
    int busy = 0;
    int turns = 0;
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      // Each writer owns every fourth player, so its flushes mix both regions.
      for (int w = 0; w < 4; w++) {
        int offset = w;
        workers.submit(() -> {
          try {
            var last = List.<Input>of();
            for (int sequence = 1; sequence <= each; sequence++) {
              var group = new ArrayList<Input>();
              for (int i = offset; i < players.size(); i += 4) {
                var command = next(players.get(i), sequence);
                typed.put(
                    command.getCommandId(),
                    new Typed(command.getPlayer().getCharacterId(), sequence));
                group.add(Input.move(command, 0));
              }
              last = List.copyOf(group);
              // A lost or skipped reply repeats the same IDs until every one is settled.
              for (int attempt = 0; !group.isEmpty() && attempt < 1000; attempt++) {
                List<Optional<RegionIntake.Reply>> replies;
                try {
                  replies = store.save(group);
                } catch (DataAccessException problem) {
                  assertThat(problem.sqlState()).isEqualTo("55P03");
                  continue;
                }
                var left = new ArrayList<Input>();
                for (int i = 0; i < group.size(); i++) {
                  if (replies.get(i).isEmpty()) left.add(group.get(i));
                  else {
                    assertThat(replies.get(i).get().decision())
                        .isIn(Admission.ACCEPT, Admission.REPEATED);
                  }
                }
                group = left;
              }
              assertThat(group).isEmpty();
            }
            // Repeats take the same locks, so intake never pauses but the queue can drain.
            while (System.nanoTime() < quiet) {
              try {
                store.save(last);
              } catch (DataAccessException problem) {
                assertThat(problem.sqlState()).isEqualTo("55P03");
              }
            }
          } catch (Throwable problem) {
            unexpected.add(problem);
          } finally {
            writers.countDown();
          }
        });
      }
      var ticks = new long[] {0, 0};
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (writers.getCount() > 0 || scalar("select count(*) from gs_region_command") > 0) {
        assertThat(System.nanoTime()).isLessThan(end);
        assertThat(unexpected).isEmpty();
        for (int i = 0; i < 2; i++) {
          boolean typing = writers.getCount() > 0;
          var picked = pick(owners.get(i), ticks[i]);
          if (typing) turns++;
          if (picked == null) {
            if (typing) busy++;
            continue;
          }
          if (picked.getMovesCount() > 0) {
            Optional<Sealed> batch;
            try {
              batch = store.seal(picked, plan(picked, false));
            } catch (DataAccessException problem) {
              assertThat(problem.sqlState()).isEqualTo("55P03");
              continue;
            }
            if (batch.isEmpty()) continue;
            for (int attempt = 0; ; attempt++) {
              try {
                store.finish(owners.get(i), batch.get(), answers(batch.get()));
                break;
              } catch (DataAccessException problem) {
                if (!"55P03".equals(problem.sqlState()) || attempt == 100) throw problem;
              }
            }
          }
          ticks[i]++;
        }
      }
      lastTick = Math.min(ticks[0], ticks[1]) - 1;
    }
    assertThat(unexpected).isEmpty();
    // Nothing else locks these regions, so typing alone must never make a pick skip one.
    assertThat(turns).isPositive();
    assertThat(busy).isZero();
    assertThat(lastTick).isGreaterThanOrEqualTo(each - 1L);
    assertThat(typed).hasSize(players.size() * each);
    var applied =
        db.fetch(
            "select command_id::text,actor_id::text from gs_command_history where state='APPLIED'"
                + " order by tick_id");
    assertThat(applied.getValues(0, String.class))
        .containsExactlyInAnyOrderElementsOf(typed.keySet());
    assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(typed.size());
    assertThat(scalar("select sum(places_used) from gs_command_session")).isZero();
    // An actor moves at most once in a tick, in the order typed.
    assertThat(
            scalar(
                "select count(*) from (select actor_id,tick_id from gs_command_history group by 1,2"
                    + " having count(*)>1) twice"))
        .isZero();
    var sequences = new HashMap<String, List<Integer>>();
    for (var row : applied) {
      var command = typed.get(row.get(0, String.class));
      assertThat(row.get(1, String.class)).isEqualTo(command.actor());
      sequences
          .computeIfAbsent(command.actor(), ignored -> new ArrayList<>())
          .add(command.sequence());
    }
    var expected = IntStream.rangeClosed(1, each).boxed().toList();
    for (var player : players)
      assertThat(sequences.get(player.getPlayer().getCharacterId())).isEqualTo(expected);
  }

  private enum Fault {
    ERROR_BEFORE,
    ERROR_AFTER,
    CONNECTION_LOST
  }

  private record Mixed(Sealed batch, Optional<MoveBatchAnswers> world, String waiting) {
    List<RegionCommands.Outcome> finish(RegionCommands store, RegionOwner owner) {
      return store.finish(owner, batch, world);
    }
  }

  /** An applied step, one that World refuses, one refused by its plan and one later command. */
  private Mixed mixedBatch() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    var cole = player(OWNER, 4);
    var later = next(ash, 2);
    store.save(List.of(step(ash), step(bryn), step(cole), step(later)));
    var pick = pick(OWNER, 0);
    assertThat(pick.getMovesCount()).isEqualTo(3);
    var plans = PlanMovesResponse.newBuilder().setTurn(pick.getTurn());
    for (var move : pick.getMovesList())
      plans.addPlans(
          (move.getCommandId().equals(cole.getCommandId()) ? WALL : ROUTE)
              .toBuilder().setMove(move));
    var sealed = store.seal(pick, plans.build()).orElseThrow();
    var world = answers(sealed).orElseThrow().toBuilder();
    for (var answer : world.getAnswersBuilderList())
      if (answer.getCommandId().equals(bryn.getCommandId())) answer.setRefusedReason("ROOM_FULL");
    return new Mixed(sealed, Optional.of(world.build()), later.getCommandId());
  }

  private static List<String> rows() {
    var rows = new ArrayList<String>();
    for (var table :
        List.of(
            "gs_region_command",
            "gs_command_batch",
            "gs_command_region",
            "gs_command_actor",
            "gs_command_session",
            "gs_command_history",
            "gs_tick_notice"))
      rows.addAll(
          db.fetch("select ? || to_jsonb(t)::text as line from " + table + " t order by 1", table)
              .map(r -> r.get(0, String.class)));
    return rows;
  }

  private void assertEndedOnce(Mixed mixed) throws Exception {
    var commands = mixed.batch().plans().stream().map(p -> p.getMove().getCommandId()).toList();
    assertThat(
            db.fetch("select command_id::text from gs_command_history")
                .map(r -> r.get(0, String.class)))
        .containsExactlyInAnyOrderElementsOf(commands);
    assertThat(
            db.fetch("select command_id::text from gs_region_command")
                .map(r -> r.get(0, String.class)))
        .containsExactly(mixed.waiting());
    assertThat(scalar("select sum(places_used)::int from gs_command_session")).isOne();
    assertThat(scalar("select count(*) from gs_command_region where open_batch_id is null"))
        .isOne();
    var told = new ArrayList<String>();
    for (var row : db.fetch("select payload from gs_tick_notice"))
      for (var entry : TickNoticePayload.parseFrom(row.get(0, byte[].class)).getEntriesList())
        if (entry.hasCommandId()) told.add(entry.getCommandId());
    assertThat(told).containsExactlyInAnyOrderElementsOf(commands);
  }

  private static SQLException broken(String message) {
    return new SQLException(message, "XX000");
  }

  @Test
  void anErrorAtAnyFinishingStatementLeavesTheWholeBatchForOneLaterFinish() throws Exception {
    for (var fault : Fault.values()) {
      for (boolean takeover : List.of(false, true)) {
        int at = 1;
        while (true) {
          reset();
          var mixed = mixedBatch();
          var before = rows();
          var seen = new AtomicInteger();
          int target = at;
          var faulty = DSL.using(POOL, SQLDialect.POSTGRES);
          faulty
              .configuration()
              .set(
                  ExecuteListener.onExecuteStart(
                          c -> {
                            if (seen.incrementAndGet() != target) return;
                            if (fault == Fault.ERROR_BEFORE)
                              throw new DataAccessException("forced", broken("forced"));
                            if (fault == Fault.CONNECTION_LOST) {
                              try {
                                endBackend(c.connection());
                              } catch (SQLException failure) {
                                throw new IllegalStateException(failure);
                              }
                            }
                          })
                      .onExecuteEnd(c -> {
                        if (seen.get() == target && fault == Fault.ERROR_AFTER)
                          throw new DataAccessException("forced", broken("forced"));
                      }));
          var failing =
              new PostgresRegionCommands(
                  faulty, "commands", () -> List.of(target(OWNER)), Duration.ofSeconds(5));
          if (seen.get() != 0) throw new AssertionError("The store used SQL when built");
          Throwable failure = catchThrowable(() -> mixed.finish(failing, OWNER));
          if (seen.get() < target) {
            assertThat(failure).isNull();
            assertEndedOnce(mixed);
            break;
          }
          String step = fault + " at statement " + target;
          assertThat(failure).as(step).isInstanceOf(RuntimeException.class);
          assertThat(Status.fromThrowable(failure).getCode())
              .as(step)
              .isEqualTo(Status.Code.UNKNOWN);
          assertThat(rows()).as(step).isEqualTo(before);
          finishOnceMore(mixed, takeover);
          at++;
        }
        assertThat(at).isGreaterThan(8);
      }
    }
  }

  private void finishOnceMore(Mixed mixed, boolean takeover) throws Exception {
    var recovery = connect();
    var owner = OWNER;
    if (takeover) {
      boolean ended =
          scalar("select count(*) from gs_command_region where open_batch_id is null") == 1;
      owner = NEXT;
      assertThat(recovery.install(TAKEOVER, NEXT, NEXT_TOKEN).open())
          .isEqualTo(ended ? Optional.empty() : Optional.of(mixed.batch()));
    }
    var outcomes = mixed.finish(recovery, owner);
    assertThat(outcomes).hasSize(3);
    assertThat(outcomes).filteredOn(o -> o.state() == State.APPLIED).hasSize(1);
    assertThat(outcomes).filteredOn(o -> o.reason().equals("ROOM_FULL")).hasSize(1);
    assertEndedOnce(mixed);
    var ended = rows();
    assertThat(mixed.finish(connect(), owner)).isEqualTo(outcomes);
    assertThat(rows()).isEqualTo(ended);
  }

  private static void endBackend(Connection connection) throws SQLException {
    int pid = connection.unwrap(PGConnection.class).getBackendPID();
    db.execute("select pg_terminate_backend(?)", pid);
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (db.fetchSingle("select count(*) from pg_stat_activity where pid=?", pid)
            .get(0, Integer.class)
        > 0) {
      assertThat(System.nanoTime()).isLessThan(limit);
      Thread.onSpinWait();
    }
  }

  private record BrokenCommit(TransactionProvider real, boolean committed)
      implements TransactionProvider {
    @Override
    public void begin(TransactionContext context) {
      real.begin(context);
    }

    @Override
    public void commit(TransactionContext context) {
      if (!committed) context.dsl().connection(RegionCommandPostgresIntegrationTest::endBackend);
      real.commit(context);
      throw new DataAccessException("reply lost", new SQLException("reply lost", "08006"));
    }

    @Override
    public void rollback(TransactionContext context) {
      if (!committed) real.rollback(context);
    }
  }

  private static PostgresRegionCommands brokenCommit(boolean committed) {
    var configuration =
        new DefaultConfiguration()
            .set(SQLDialect.POSTGRES)
            .set(new DataSourceConnectionProvider(POOL));
    configuration.set(new BrokenCommit(configuration.transactionProvider(), committed));
    return new PostgresRegionCommands(
        DSL.using(configuration), "commands", () -> List.of(target(OWNER)), Duration.ofSeconds(5));
  }

  @Test
  void aFailedOrUnansweredFinishingCommitStillEndsEachCommandOnce() throws Exception {
    for (boolean committed : List.of(false, true)) {
      for (boolean takeover : List.of(false, true)) {
        reset();
        var mixed = mixedBatch();
        var before = rows();
        var failing = brokenCommit(committed);
        assertThatThrownBy(() -> mixed.finish(failing, OWNER)).isInstanceOf(RuntimeException.class);
        if (committed) assertEndedOnce(mixed);
        else assertThat(rows()).isEqualTo(before);
        finishOnceMore(mixed, takeover);
      }
    }
  }

  @Test
  void aSaveUnderWayDoesNotHoldUpAFinish() throws Exception {
    var mixed = mixedBatch();
    var other = player(OWNER, 4);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var saving = hold(workers, tx -> admit(tx, step(other)));
      assertThat(mixed.finish(store, OWNER)).hasSize(3);
      assertEndedOnce(mixed);
      assertThat(saving.commit().getFirst().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
    }
    assertThat(scalar("select count(*) from gs_region_command")).isEqualTo(2);
    assertThat(pick(OWNER, 1).getMovesList())
        .extracting(PickedMove::getCommandId)
        .containsExactly(other.getCommandId());
  }

  private static final String CROWDED =
      "gs_command_actor,gs_command_session,gs_region_command,gs_command_region";

  /**
   * Fifty players join and move among 20,000 in one world. PostgreSQL's estimates are poor when
   * many worlds share the tables, or when the statistics are older than the crowd.
   */
  @ParameterizedTest
  @CsvSource({"0,true", "199,true", "0,false"})
  void joiningAndMovingInACrowdedWorldReadOnlyTheirOwnRows(int otherWorlds, boolean fresh)
      throws Exception {
    // Row counts of one connection can be flushed and read exactly.
    try (var one = new HikariDataSource()) {
      one.setJdbcUrl(POOL.getJdbcUrl());
      one.setUsername(POOL.getUsername());
      one.setPassword(POOL.getPassword());
      one.setMaximumPoolSize(1);
      var single = DSL.using(one, SQLDialect.POSTGRES);
      // Only count store calls, excluding the statistics probes on this same connection.
      var statements = new AtomicInteger();
      var measured =
          DSL.using(
              single
                  .configuration()
                  .deriveAppending(
                      ExecuteListener.onExecuteStart(c -> statements.incrementAndGet())));
      store =
          new PostgresRegionCommands(
              measured, "commands", () -> List.of(target(OWNER)), Duration.ofSeconds(5));
      autovacuum(false);
      player(OWNER, 1);
      if (!fresh) db.execute("analyze " + CROWDED);
      crowd(single, 20000, otherWorlds);
      if (fresh) db.execute("analyze " + CROWDED);
      rowsRead(single);
      // The driver keeps a statement prepared after five uses. PostgreSQL can then reuse its plan.
      for (int tick = 0; tick < 12; tick++) {
        var read = new java.util.LinkedHashMap<String, Long>();
        var inputs = IntStream.range(0, 50).mapToObj(i -> step(player(OWNER, 4))).toList();
        read.put("play", rowsRead(single));
        statements.set(0);
        assertThat(store.save(inputs))
            .hasSize(50)
            .allMatch(r -> r.orElseThrow().decision() == Admission.ACCEPT);
        int intake = statements.getAndSet(0);
        read.put("save", rowsRead(single));
        var request = pick(OWNER, tick);
        assertThat(request.getMovesCount()).isEqualTo(50);
        int picking = statements.getAndSet(0);
        read.put("pick", rowsRead(single));
        var batch = seal(request, false);
        int sealing = statements.getAndSet(0);
        read.put("seal", rowsRead(single));
        assertThat(store.finish(OWNER, batch, answers(batch))).hasSize(50);
        var work = new MoveWork(intake, picking, sealing, statements.get());
        read.put("finish", rowsRead(single));
        if (tick == 0 || tick == 11)
          System.out.printf(
              "Rows read by 50 steps among 20000, %d other worlds, fresh=%s, tick %d: %s, %s%n",
              otherWorlds, fresh, tick, read, work);
        assertThat(read).allSatisfy((phase, rows) -> assertThat(rows).as(phase).isLessThan(2000));
      }
    } finally {
      autovacuum(true);
    }
  }

  private static void autovacuum(boolean enabled) {
    for (var table : CROWDED.split(","))
      db.execute(
          "alter table "
              + table
              + (enabled ? " reset (autovacuum_enabled)" : " set (autovacuum_enabled=false)"));
  }

  /** In a world this small, PostgreSQL would rather read everybody, and all their history. */
  @Test
  void savingOneStepInASmallWorldReadsOnlyThatPlayersRows() throws Exception {
    try (var one = new HikariDataSource()) {
      one.setJdbcUrl(POOL.getJdbcUrl());
      one.setUsername(POOL.getUsername());
      one.setPassword(POOL.getPassword());
      one.setMaximumPoolSize(1);
      var single = DSL.using(one, SQLDialect.POSTGRES);
      store =
          new PostgresRegionCommands(
              single, "commands", () -> List.of(target(OWNER)), Duration.ofSeconds(5));
      autovacuum(false);
      player(OWNER, 1);
      crowd(single, 500, 0);
      // Use the same valid waiting service-command fixture for each copied actor.
      // A scan of the entire crowd's queue must not slip under the per-save limit.
      // Keep the setup reads and measured writes on the backend flushed by rowsRead.
      saveServiceCommand(single);
      assertThat(
              single
                  .fetchSingle("select count(*) from gs_region_command where state='WAITING'")
                  .get(0, Integer.class))
          .isEqualTo(501);
      single.execute("analyze " + CROWDED);
      single.execute(
          """
          insert into gs_command_history(tenant_id,game_instance_id,command_id,actor_id,region_id,region_epoch,
            finished_at,content_fingerprint,state,reason)
          select tenant_id,game_instance_id,uuidv7(),actor_id,region_id,region_epoch,now(),sha256('old'),
            'LOST_BEFORE_STAGING','OLD' from gs_command_actor
          """);
      for (int i = 0; i < 12; i++) {
        var input = step(player(OWNER, 4));
        rowsRead(single);
        assertThat(store.save(List.of(input)).getFirst().orElseThrow().decision())
            .isEqualTo(Admission.ACCEPT);
        assertThat(rowsRead(single)).isLessThan(50);
      }
    } finally {
      autovacuum(true);
    }
  }

  @Test
  void pickingOneRegionDoesNotReadOtherRegionsWaitingCommands() throws Exception {
    try (var one = new HikariDataSource()) {
      one.setJdbcUrl(POOL.getJdbcUrl());
      one.setUsername(POOL.getUsername());
      one.setPassword(POOL.getPassword());
      one.setMaximumPoolSize(1);
      var single = DSL.using(one, SQLDialect.POSTGRES);
      store =
          new PostgresRegionCommands(
              single, "commands", () -> List.of(target(OWNER)), Duration.ofSeconds(5));
      autovacuum(false);
      var other = OWNER.toBuilder().setRegion(REGION.toBuilder().setRegionId(uuid())).build();
      activate(other);
      player(other, 1);
      saveServiceCommand(single);
      single.execute(
          """
          insert into gs_region_command
          select (jsonb_populate_record(c,jsonb_build_object('command_id',uuidv7(),
            'actor_id',gen_random_uuid(),'depends_on_place',n%2=0))).*
          from gs_region_command c cross join generate_series(1,2000) n
          """);
      var input = step(player(OWNER, 4));
      assertThat(store.save(List.of(input)).getFirst().orElseThrow().decision())
          .isEqualTo(Admission.ACCEPT);
      single.execute("analyze " + CROWDED);
      rowsRead(single);
      assertThat(pick(OWNER, 0).getMovesCount()).isOne();
      assertThat(rowsRead(single)).isLessThan(100);
    } finally {
      autovacuum(true);
    }
  }

  /** Copies the only player into this world many times and into each other world 100 times. */
  private static void crowd(DSLContext single, int people, int otherWorlds) {
    single.execute(
        """
        with worlds as materialized (
          select tenant_id t,game_instance_id i,region_id r,namespace_id ns,?::int people from gs_command_actor
          union all select gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),100
          from generate_series(1,?)
        ), regions as (
          insert into gs_command_region select (jsonb_populate_record(g,
            jsonb_build_object('tenant_id',t,'game_instance_id',i,'region_id',r))).*
          from gs_command_region g cross join worlds where g.region_id<>r
        ), people as materialized (
          select w.*,gen_random_uuid() a,gen_random_uuid() s from worlds w cross join generate_series(1,people)
        ), sessions as (
          insert into gs_command_session(tenant_id,game_instance_id,namespace_id,actor_id,session_id,subject_id,
            binding_generation,connection_server,front_end_generation,capacity)
          select t,i,ns,a,s,gen_random_uuid(),1,'holder',1,4 from people
        )
        insert into gs_command_actor(tenant_id,game_instance_id,region_id,region_epoch,namespace_id,actor_id,
          open_binding_generation) select t,i,r,1,ns,a,1 from people
        """,
        people,
        otherWorlds);
  }

  private long lastRowsRead;

  private long rowsRead(DSLContext single) {
    single.execute("select pg_stat_force_next_flush()");
    long now =
        db.fetchSingle(
                "select sum(seq_tup_read+idx_tup_fetch) from pg_stat_user_tables"
                    + " where schemaname=current_schema()"
                    + " and (relname=any(string_to_array(?,',')) or relname like 'gs_history_%')",
                CROWDED)
            .get(0, Long.class);
    long read = now - lastRowsRead;
    lastRowsRead = now;
    return read;
  }
}
