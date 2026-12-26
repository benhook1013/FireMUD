package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;
import static org.assertj.core.api.Assertions.*;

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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandIntake;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.entitymanagement.v1.ItemAnswer;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamelogic.v1.SpeechPlan;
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
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import net.firedevops.firemud.gamesession.v1.TickNoticePayload;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import org.assertj.core.util.Throwables;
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
import org.postgresql.PGConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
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
    var player =
        FIRST.getPlayer().toBuilder()
            .setAccountId(uuid())
            .setCharacterId(uuid())
            .setSessionId(uuid());
    var c = next(FIRST, 1).toBuilder().setExpectedOwner(owner).setPlayer(player).build();
    open(c, capacity);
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

  private List<Integer> counts(int n, long tick) {
    var inputs = IntStream.range(0, n).mapToObj(i -> step(player(OWNER, 1))).toList();
    SQL.set(0);
    assertThat(store.save(inputs)).allMatch(r -> r.orElseThrow().decision() == Admission.ACCEPT);
    int intake = SQL.get();
    var request = pick(OWNER, tick);
    assertThat(request.getMovesCount()).isEqualTo(n);
    SQL.set(0);
    var batch = seal(request, false);
    int sealing = SQL.get();
    SQL.set(0);
    assertThat(store.finish(OWNER, batch, answers(batch))).hasSize(n);
    int finishing = SQL.get();
    assertThat(store.pending(10)).hasSize(1);
    var notice = store.pending(1).iterator().next();
    assertThat(notice.results()).hasSize(n).allMatch(r -> r.room().orElseThrow() == 102);
    store.acknowledgeNotices(List.of(notice.id()));
    return List.of(intake, sealing, finishing);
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
        assertThat(reply.stored().orElseThrow().firstTick()).isEqualTo(idle ? 1L : 0L);
      }
      assertThat(pick(OWNER, idle ? 1 : 0).getMovesCount()).isEqualTo(50);
    }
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

  @Test
  void eligibleServiceWorkIsNeitherAMoveNorIdleAndNeverConsumesPlayerCapacity() {
    var c = player(OWNER, 1);
    var other = OWNER.toBuilder().setRegion(REGION.toBuilder().setRegionId(uuid())).build();
    activate(other);
    db.execute(
        """
        insert into gs_region_command(tenant_id,game_instance_id,region_id,region_epoch,namespace_id,actor_id,
             command_id,command_revision,actor_order,due_tick_id,first_tick,accepted_at,priority,cost,
             depends_on_place,is_step,playable_state_scope,content_fingerprint,normalized_request,
             source_kind,lane,state)
          select tenant_id,game_instance_id,region_id,region_epoch,namespace_id,actor_id,
             uuidv7(),1,1,0,0,now(),0,1,false,false,'SHARED',sha256('timer'),'timer',
             'automation-scripting-service','EFFECT','WAITING' from gs_command_actor
        """);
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
    save(next(c, 2));
    var installed = store.install(target, next, "b".repeat(64));
    assertThat(installed.lastTick()).isEqualTo(-1);
    assertThat(store.active(next, "b".repeat(64), "commands")).isFalse();
    assertThat(store.activate(next, Map.of())).isTrue();
    assertThat(store.status(step(next(c, 3))).stored()).isEmpty();
    assertThat(scalar("select count(*) from gs_command_history where state='LOST_BEFORE_STAGING'"))
        .isOne();
    assertThat(scalar("select last_actor_order from gs_command_actor where last_step_tick is null"))
        .isEqualTo(2);
    assertThat(save(next(c, 3).toBuilder().setExpectedOwner(next).build()).decision())
        .isEqualTo(Admission.ACCEPT);
    assertThat(pick(next, 0).getMovesCount()).isOne();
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
        command, PlayerAction.newBuilder().setKind(PlayerAction.Kind.SAY).setText("hello").build());
  }

  private static PlanMovesResponse mixed(PlanMovesRequest pick) {
    var result = PlanMovesResponse.newBuilder().setTurn(pick.getTurn());
    for (var move : pick.getMovesList()) {
      if (!move.hasAction()) result.addPlans(ROUTE.toBuilder().setMove(move));
      else if (move.getAction().getKind() == PlayerAction.Kind.GET)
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
    db.execute("update gs_region_command set first_tick=due_tick_id");
    var second = seal(pick(OWNER, 1), false);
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
    assertThat(pick(OWNER, 2).getMovesList()).isEmpty();
    assertThat(scalar("select count(*) from gs_command_history where reason='PLACE_UNCONFIRMED'"))
        .isOne();
    place(c, "Ash", 102, 6);
    var last = next(c, 4).toBuilder().setPathNumber(2).build();
    store.save(List.of(action(last, GET_LAMP.getAction())));
    assertThat(pick(OWNER, 3).getMovesCount()).isOne();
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
    assertThat(pick.getMoves(0).getAction().getKind()).isEqualTo(PlayerAction.Kind.SAY);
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
    var subset = sealed.entity().orElseThrow();
    var member = subset.getMembers(0);
    var entity =
        ItemBatchAnswers.newBuilder()
            .setBatchId(sealed.id())
            .setDigest(subset.getDigest())
            .addAnswers(
                ItemAnswer.newBuilder()
                    .setOrdinal(member.getOrdinal())
                    .setCommandId(bryn.getCommandId())
                    .setEffectId(member.getEffectId())
                    .setApplied(Empty.getDefaultInstance()))
            .build();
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

  private enum Fault {
    ERROR_BEFORE,
    ERROR_AFTER,
    CONNECTION_LOST
  }

  private record Mixed(
      Sealed batch, Optional<MoveBatchAnswers> world, ItemBatchAnswers entity, String waiting) {
    List<RegionCommands.Outcome> finish(RegionCommands store, RegionOwner owner) {
      return store.finishItems(owner, batch, world, entity);
    }
  }

  /** An applied step, a refused step, an applied item, a spoken line and one later command. */
  private Mixed mixedBatch() {
    var ash = player(OWNER, 4);
    var bryn = player(OWNER, 4);
    var cole = player(OWNER, 4);
    var dara = player(OWNER, 4);
    place(ash, "Ash", 101, 5);
    place(bryn, "Bryn", 101, 5);
    place(cole, "Cole", 101, 5);
    place(dara, "Dara", 101, 5);
    store.entityReady(OWNER);
    var later = next(ash, 2);
    store.save(
        List.of(step(ash), step(cole), action(bryn, GET_LAMP.getAction()), say(dara), step(later)));
    var pick = pick(OWNER, 0);
    assertThat(pick.getMovesCount()).isEqualTo(4);
    var sealed = store.seal(pick, mixed(pick)).orElseThrow();
    var moves = answers(sealed).orElseThrow().toBuilder();
    for (var answer : moves.getAnswersBuilderList())
      if (answer.getCommandId().equals(cole.getCommandId())) answer.setRefusedReason("ROOM_FULL");
    var subset = sealed.entity().orElseThrow();
    var member = subset.getMembers(0);
    var entity =
        ItemBatchAnswers.newBuilder()
            .setBatchId(sealed.id())
            .setDigest(subset.getDigest())
            .addAnswers(
                ItemAnswer.newBuilder()
                    .setOrdinal(member.getOrdinal())
                    .setCommandId(bryn.getCommandId())
                    .setEffectId(member.getEffectId())
                    .setApplied(Empty.getDefaultInstance()))
            .build();
    return new Mixed(sealed, Optional.of(moves.build()), entity, later.getCommandId());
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
      var next = recovery.targets().iterator().next();
      if (next.prior().isPresent()
          && scalar("select count(*) from gs_command_region where open_batch_id is null") == 1) {
        owner =
            next.prior().orElseThrow().toBuilder()
                .setOwnerCount(2)
                .setExecutorFence(uuid())
                .build();
        assertThat(recovery.install(next, owner, TOKEN).open()).isEmpty();
      } else {
        owner = installNext(recovery, mixed.batch());
      }
    }
    var outcomes = mixed.finish(recovery, owner);
    assertThat(outcomes).hasSize(4);
    assertThat(outcomes).filteredOn(o -> o.state() == State.APPLIED).hasSize(3);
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

  @Test
  void aFailedOrUnansweredFinishingCommitStillEndsEachCommandOnce() throws Exception {
    for (boolean committed : List.of(false, true)) {
      for (boolean takeover : List.of(false, true)) {
        reset();
        var mixed = mixedBatch();
        var before = rows();
        var configuration =
            new DefaultConfiguration()
                .set(SQLDialect.POSTGRES)
                .set(new DataSourceConnectionProvider(POOL));
        configuration.set(new BrokenCommit(configuration.transactionProvider(), committed));
        var failing =
            new PostgresRegionCommands(
                DSL.using(configuration),
                "commands",
                () -> List.of(target(OWNER)),
                Duration.ofSeconds(5));
        assertThatThrownBy(() -> mixed.finish(failing, OWNER)).isInstanceOf(RuntimeException.class);
        if (committed) assertEndedOnce(mixed);
        else assertThat(rows()).isEqualTo(before);
        finishOnceMore(mixed, takeover);
      }
    }
  }

  @Test
  void finishBehindASlowSaveFailsOnTheRowLockAndThenEndsOnce() throws Exception {
    var mixed = mixedBatch();
    var other = player(OWNER, 4);
    place(other, "Eve", 101, 5);
    var before = rows();
    var saving = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var statements = new AtomicInteger();
    var slow = DSL.using(POOL, SQLDialect.POSTGRES);
    // Statements 1 and 2 set up the transaction. Statement 3 shares the region's row.
    slow.configuration()
        .set(
            ExecuteListener.onExecuteStart(c -> {
              if (statements.incrementAndGet() != 4) return;
              saving.countDown();
              try {
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
              } catch (InterruptedException stopped) {
                throw new IllegalStateException(stopped);
              }
            }));
    var intake =
        new PostgresRegionCommands(
            slow, "commands", () -> List.of(target(OWNER)), Duration.ofSeconds(5));
    try (var worker = Executors.newSingleThreadExecutor()) {
      var saved = worker.submit(() -> intake.save(List.of(say(other))));
      assertThat(saving.await(10, TimeUnit.SECONDS)).isTrue();
      var failure = catchThrowable(() -> mixed.finish(store, OWNER));
      release.countDown();
      assertThat(failure).hasRootCauseInstanceOf(SQLException.class);
      assertThat(((SQLException) Throwables.getRootCause(failure)).getSQLState())
          .isEqualTo("55P03");
      assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(Status.Code.UNKNOWN);
      assertThat(rows()).containsAll(before);
      assertThat(saved.get().getFirst().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
    }
    assertThat(mixed.finish(store, OWNER)).hasSize(4);
    assertThat(scalar("select count(*) from gs_command_history")).isEqualTo(4);
    assertThat(scalar("select count(*) from gs_region_command")).isEqualTo(2);
  }
}
