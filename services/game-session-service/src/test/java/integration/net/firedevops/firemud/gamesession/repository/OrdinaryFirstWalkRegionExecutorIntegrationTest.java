package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.SetArgs;
import io.lettuce.core.protocol.CommandType;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingProvisionalCasEvidence;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;
import org.awaitility.Awaitility;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.BeanUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Drives the region executor over the real admission, movement ledger, PostgreSQL and Redis owners.
 * World's movement answers and Game Logic's plan are controlled inputs.
 */
@Testcontainers(disabledWithoutDocker = true)
class OrdinaryFirstWalkRegionExecutorIntegrationTest
    extends CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTestSupport {
  private static final long FROM_ROOM = 101;
  private static final long TO_ROOM = 102;

  @Container
  private static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  private final CanonicalWorldMovementClient world = mock(CanonicalWorldMovementClient.class);
  private final GameLogicClient planner = mock(GameLogicClient.class);
  private final Map<UUID, WorldReceipt> worldReceipts = new ConcurrentHashMap<>();
  private final AtomicBoolean loseWorldAnswers = new AtomicBoolean();
  private OriginalNewFinalAdmissionSource committed;
  private CanonicalMovementBatchRepository batches;
  private GameplayCommandRepository commands;
  private CanonicalMovementExecutor movement;

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @BeforeEach
  void admitOnePlayer() throws Exception {
    // The pending-move script also deletes; the shared admission fixture never needs that.
    admin.aclSetuser(
        PRINCIPAL, new AclSetuserArgs().addCommand(CommandType.HDEL).addCommand(CommandType.DEL));
    committed = commitOriginalForRegionProof();
    batches = new CanonicalMovementBatchRepository(fixture.dsl());
    commands = new GameplayCommandRepository(fixture.dsl());
    when(world.readRoute(any(), any(), eq("north"), any()))
        .thenReturn(
            Optional.of(
                CanonicalWorldMovementRoute.newBuilder()
                    .setFromRoomInstanceId(FROM_ROOM)
                    .setFromLocationVersion(4)
                    .setToRoomInstanceId(TO_ROOM)
                    .build()));
    when(world.readRoute(any(), any(), eq("south"), any())).thenReturn(Optional.empty());
    when(planner.planCanonicalMove(any(), any(), any())).thenReturn(TO_ROOM);
    worldCommits();
    doAnswer(
            call -> {
              RetainedMove move = call.getArgument(0);
              if (loseWorldAnswers.get()) throw new IllegalStateException("World is unavailable");
              return Optional.ofNullable(worldReceipts.get(move.root().effectId()));
            })
        .when(world)
        .settle(any(), any());
    when(world.readReceipt(any(), any()))
        .thenAnswer(call -> {
          RetainedMove move = call.getArgument(0);
          if (loseWorldAnswers.get() && worldReceipts.containsKey(move.root().effectId())) {
            throw new IllegalStateException("World is unavailable");
          }
          return Optional.ofNullable(worldReceipts.get(move.root().effectId()));
        });
  }

  private void worldCommits() {
    doAnswer(
            call -> {
              RetainedMove move = call.getArgument(0);
              worldReceipts.put(
                  move.root().effectId(),
                  new WorldReceipt(
                      move.root().effectId(), move.root().requestDigest(), TO_ROOM, 5));
              if (loseWorldAnswers.get()) {
                throw new IllegalStateException("World answer was lost");
              }
              return worldReceipts.get(move.root().effectId());
            })
        .when(world)
        .commit(any(), any());
  }

  @Test
  void executesOneQueuedMoveRefusesAnImpossibleOneAndStopsCleanly() {
    var installation = regionBinding.installation();
    assertThat(installation.evidence).isNotNull();
    var moved = queue("move north");
    try (var executor = executor(installation, () -> {})) {
      assertThat(executor.running()).isFalse();
      executor.start();
      assertThat(executor.running()).isTrue();
      awaitOutcome(moved, "APPLIED");
      // No exit that way: the command is refused without effect and does not block the region.
      var blocked = queue("move south");
      awaitOutcome(blocked, "FAILED");
      assertThat(reread(blocked).getGameplayResult()).isEqualTo("NOT_APPLIED");
      executor.close();
      assertThat(executor.running()).isFalse();
      assertThatThrownBy(executor::start).isInstanceOf(IllegalStateException.class);

      var late = queue("move north");
      assertThat(reread(late).getExecutionOutcome()).isEqualTo("ACCEPTED");
    }
    verify(world, times(1)).commit(any(), any());
    var status =
        new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
            .find(installation.source)
            .orElseThrow();
    assertThat(status.lastCommittedTickId()).isZero();
    assertThat(status.executorFence()).isEqualTo(installation.status.executorFence());
    // Nothing here released or renewed login's lease.
    assertThat(admin.pttl(ascii(installation.grant.key()))).isBetween(1L, 30_000L);
  }

  @Test
  void anAdmittedPlayersMoveIsRetainedOnceAndRunOnlyByItsRegionExecutor() {
    var admission = admission();
    var target = target();
    try (var executor = executor(regionBinding.installation(), () -> {})) {
      java.util.function.Predicate<UUID> serving =
          region ->
              executor.running() && regionBinding.installation().status.regionId().equals(region);
      var owner = commandOwner(serving, Duration.ofSeconds(20));
      var hasty = commandOwner(region -> true, Duration.ZERO);

      assertThat(owner.move(admission, target, move("north"), () -> true))
          .isEqualTo(OrdinaryGameplayCommandOwner.MoveOutcome.REGION_UNAVAILABLE);
      assertThat(commands.hasUnsettledCanonicalMove(admission.originalTransitionId())).isFalse();

      // Before the executor runs, the retained move waits and is not joined by a second one.
      assertThat(hasty.move(admission, target, move("north"), () -> true))
          .isEqualTo(OrdinaryGameplayCommandOwner.MoveOutcome.PENDING);
      assertThat(hasty.move(admission, target, move("north"), () -> true))
          .isEqualTo(OrdinaryGameplayCommandOwner.MoveOutcome.EARLIER_MOVE_PENDING);
      executor.start();
      Awaitility.await()
          .atMost(Duration.ofSeconds(20))
          .until(() -> !commands.hasUnsettledCanonicalMove(admission.originalTransitionId()));
      verify(world, times(1)).commit(any(), any());

      assertThat(owner.move(admission, target, move("south"), () -> true))
          .isEqualTo(OrdinaryGameplayCommandOwner.MoveOutcome.NOT_APPLIED);
      verify(world, times(1)).commit(any(), any());

      // The database, not only the caller, refuses a move of any other admission.
      when(admission.finalSessionSha256()).thenReturn("0".repeat(64));
      assertThatThrownBy(() -> owner.move(admission, target, move("north"), () -> true))
          .hasStackTraceContaining("exact active original NEW final receipt");
    }
  }

  @Test
  void aStalledDatabaseReleasesThePlayersCommand() {
    var owner = commandOwner(region -> true, Duration.ofSeconds(5));
    var admission = admission();
    var target = target();
    fixture
        .dsl()
        .transaction(stalled -> {
          stalled.dsl().execute("LOCK TABLE gameplay_command IN ACCESS EXCLUSIVE MODE");
          long started = System.nanoTime();
          assertThatThrownBy(() -> owner.move(admission, target, move("north"), () -> true))
              .isInstanceOf(DataAccessException.class);
          assertThat(Duration.ofNanos(System.nanoTime() - started))
              .isLessThan(Duration.ofSeconds(10));
        });
    assertThat(commands.hasUnsettledCanonicalMove(admission.originalTransitionId())).isFalse();
  }

  /** World fails briefly after the move is durably staged and before anything was sent. */
  @Test
  void aBriefFailureBeforeTheSendDoesNotHoldTheRegion() {
    var failing = new java.util.concurrent.atomic.AtomicInteger(1);
    doAnswer(
            call -> {
              if (failing.getAndDecrement() > 0) {
                throw new IllegalStateException("World is briefly unavailable");
              }
              RetainedMove move = call.getArgument(0);
              return Optional.ofNullable(worldReceipts.get(move.root().effectId()));
            })
        .when(world)
        .readReceipt(any(), any());
    var command = queue("move north");
    try (var executor = executor(regionBinding.installation(), () -> {})) {
      executor.start();
      awaitOutcome(command, "APPLIED");
    }
    assertThat(failing.get()).isNotPositive();
    verify(world, times(1)).commit(any(), any());
  }

  /** The region outlives its moves, so an ended one must not stay in this process's memory. */
  @Test
  void aMoveEndedByRecoveryBeforeItsSendIsForgotten() {
    doThrow(new IllegalStateException("World receipts are unavailable"))
        .when(world)
        .readReceipt(any(), any());
    try (var executor = executor(regionBinding.installation(), () -> {})) {
      executor.start();
      for (int ended = 0; ended < 2; ended++) {
        awaitOutcome(queue("move north"), "FAILED");
        // The command settles just before the batch is cleared.
        Awaitility.await()
            .atMost(Duration.ofSeconds(20))
            .untilAsserted(() ->
                assertThat((java.util.Set<?>) ReflectionTestUtils.getField(movement, "unsent"))
                    .isEmpty());
      }
    }
    verify(world, times(2)).settle(any(), any());
    verify(world, times(0)).commit(any(), any());
  }

  @Test
  void restartSettlesTheMoveThatWasPendingWithoutSendingItAgain() throws Exception {
    var command = queue("move north");
    loseWorldAnswers.set(true);
    try (var executor = executor(regionBinding.installation(), () -> {})) {
      executor.start();
      Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> !worldReceipts.isEmpty());
      executor.close();
    }
    assertThat(reread(command).getExecutionOutcome()).isEqualTo("STAGED");

    // The new process owns a later fence through the existing transfer and new command objects.
    admin.pexpire(ascii(regionBinding.installation().grant.key()), 0);
    var successor = actualTransferHandoff();
    assertThat(successor.status.executorFence())
        .isGreaterThan(regionBinding.installation().status.executorFence());
    loseWorldAnswers.set(false);
    try (var executor = executor(successor, () -> {})) {
      executor.start();
      awaitOutcome(command, "APPLIED");
    }
    verify(world, times(1)).commit(any(), any());
  }

  /** The process stopped before World had the move, at each point where that can happen. */
  @ParameterizedTest
  @EnumSource(Interrupted.class)
  void aMoveThatNeverReachedWorldEndsAfterARestartAndTheNextOneRuns(Interrupted interrupted)
      throws Exception {
    var command = interrupt(interrupted);
    try (var executor = executor(successor(), () -> {})) {
      executor.start();
      awaitOutcome(command, "FAILED");
      assertThat(reread(command).getGameplayResult()).isEqualTo("NOT_APPLIED");
      awaitOutcome(queue("move north"), "APPLIED");
    }
    assertThat(worldReceipts).hasSize(1);
  }

  /** Without a new player nobody would start an executor, so teardown ends the move itself. */
  @ParameterizedTest
  @EnumSource(Interrupted.class)
  void aMoveEndsWithoutAnExecutorAndTheRegionServesOn(Interrupted interrupted) throws Exception {
    endMoveWithoutExecutor(interrupted, false);
  }

  /** Teardown has retained the logout by then, and the takeover must still accept the admission. */
  @Test
  void teardownEndsTheMoveOfALoggedOutPlayerWhoseProcessIsGone() throws Exception {
    endMoveWithoutExecutor(Interrupted.BEFORE_THE_SEND, true);
  }

  private void endMoveWithoutExecutor(Interrupted interrupted, boolean loggedOut) throws Exception {
    var command = interrupt(interrupted);
    var original = regionBinding.installation();
    if (loggedOut) retainLogout();
    var region = OrdinaryGameplayRegionCustody.Region.of(committed.candidate().bindingIdentity());
    var owner =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            scope -> original.incarnation,
            sources.resolver,
            new RuntimeIdentity(
                "game-session-service",
                "teardown-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-image"),
            Duration.ofSeconds(30),
            CLOCK);
    var transfer =
        OrdinaryFirstWalkAdmission.restartTransfer(fixture.dsl(), ownerClient, tags, CLOCK);
    try (var custody = new OrdinaryGameplayRegionCustody(owner, transfer, CLOCK);
        var serving = new OrdinaryFirstWalkRegionServing(custody::serving, executors())) {
      var moves =
          new OrdinaryFirstWalkMovementSettlement(
              fixture.dsl(),
              custody,
              serving,
              new CanonicalMovementReceiptRecoveryOwner(batches, world, ignored -> {}),
              CLOCK);
      // The earlier process may still be alive while its grant is.
      assertThatThrownBy(() -> moves.settle(fixture.transitionId()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(custody.serving(region)).isEmpty();
      admin.pexpire(ascii(original.grant.key()), 0);
      moves.settle(fixture.transitionId());
      assertThat(reread(command).getExecutionOutcome()).isEqualTo("FAILED");
      assertThat(commands.hasUnsettledCanonicalMove(fixture.transitionId())).isFalse();
      var held = custody.serving(region).orElseThrow();
      moves.settle(fixture.transitionId());
      assertThat(custody.serving(region)).containsSame(held);
      if (loggedOut) return;

      // The next admission serves the same installation.
      serving.admitted(held, target());
      awaitOutcome(queue("move north"), "APPLIED");
    }
  }

  /** The player installed last may never commit; an earlier player's move still ends. */
  @Test
  void anUnfinishedAdmissionDoesNotHoldAnEarlierPlayersMove() throws Exception {
    var command = interrupt(Interrupted.BEFORE_THE_SEND);
    var evidence = regionBinding.installation().evidence;
    var sibling = installedFor(UUID.randomUUID(), evidence, successor());
    assertThatThrownBy(sibling::serving)
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    var custody = mock(OrdinaryGameplayRegionCustody.class);
    when(custody.recover(any(), eq(fixture.transitionId()), any(), anyLong())).thenReturn(sibling);
    try (var serving = new OrdinaryFirstWalkRegionServing(asked -> Optional.empty(), executors())) {
      new OrdinaryFirstWalkMovementSettlement(
              fixture.dsl(),
              custody,
              serving,
              new CanonicalMovementReceiptRecoveryOwner(batches, world, ignored -> {}),
              CLOCK)
          .settle(fixture.transitionId());
    }
    assertThat(reread(command).getExecutionOutcome()).isEqualTo("FAILED");
    assertThat(commands.hasUnsettledCanonicalMove(fixture.transitionId())).isFalse();
  }

  /** The held region as another player's provisional installation leaves it. */
  private static Installation installedFor(
      UUID transitionId, CanonicalGameplayBindingProvisionalCasEvidence evidence, Installation held)
      throws Exception {
    var constructor = Installation.class.getDeclaredConstructors()[0];
    constructor.setAccessible(true);
    return (Installation)
        constructor.newInstance(
            ReflectionTestUtils.getField(held, "owner"),
            transitionId,
            held.worldRequest,
            evidence,
            held.source,
            held.incarnation,
            held.preparation,
            held.grant,
            held.status,
            ReflectionTestUtils.getField(held, "completedTransfer"));
  }

  /** The first step of teardown, which the end of the move follows. */
  private void retainLogout() {
    var work =
        Objects.requireNonNull(
            new CanonicalGameplayAdmittedTeardownRepository(fixture.dsl())
                .read(fixture.transitionId()));
    var session =
        admin.get(
            ascii(
                CanonicalGameplaySessionRedisKeys.session(
                    tags.assignmentForRetainedCapacityExecution(fixture.transitionId()),
                    work.candidate().bindingIdentity().bindingRef())));
    new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(fixture.dsl())
        .prepare(
            UUID.nameUUIDFromBytes(work.execution().canonicalBytes()),
            work.candidate(),
            work.finalSessionSha256(),
            work.execution(),
            session);
  }

  private enum Interrupted {
    BEFORE_THE_MARKER,
    BEFORE_STAGED,
    BEFORE_THE_SEND
  }

  /** Runs one move until its process is gone at that point, with nothing in World. */
  private GameplayCommand interrupt(Interrupted point) {
    var command = queue("move north");
    var reached = new java.util.concurrent.atomic.AtomicInteger();
    boolean staged = point == Interrupted.BEFORE_THE_SEND;
    if (staged) {
      doAnswer(
              call -> {
                reached.incrementAndGet();
                throw new IllegalStateException("The process stops here");
              })
          .when(world)
          .commit(any(), any());
    } else if (point == Interrupted.BEFORE_THE_MARKER) {
      admin.aclSetuser(PRINCIPAL, new AclSetuserArgs().removeCommand(CommandType.HSET));
    } else {
      fixture
          .dsl()
          .execute(
              """
              CREATE FUNCTION fixture_refuse_staging() RETURNS trigger LANGUAGE plpgsql AS $$
              BEGIN RAISE EXCEPTION 'The process stops here'; END; $$;
              CREATE TRIGGER aaa_fixture_refuse_staging
              BEFORE UPDATE ON game_session_canonical_movement_batch
              FOR EACH ROW WHEN (NEW.state = 'STAGED')
              EXECUTE FUNCTION fixture_refuse_staging()
              """);
    }
    loseWorldAnswers.set(true);
    try (var executor = executor(regionBinding.installation(), () -> {})) {
      executor.start();
      Awaitility.await()
          .atMost(Duration.ofSeconds(20))
          .until(() -> staged ? reached.get() > 0 : openBatchState() != null);
      executor.close();
    }
    assertThat(openBatchState()).isEqualTo(staged ? "STAGED" : "PREPARED");
    loseWorldAnswers.set(false);
    if (staged) {
      worldCommits();
    } else if (point == Interrupted.BEFORE_THE_MARKER) {
      admin.aclSetuser(PRINCIPAL, new AclSetuserArgs().addCommand(CommandType.HSET));
    } else {
      fixture
          .dsl()
          .execute(
              "DROP TRIGGER aaa_fixture_refuse_staging ON game_session_canonical_movement_batch;"
                  + " DROP FUNCTION fixture_refuse_staging()");
    }
    var identity = committed.candidate().bindingIdentity();
    var marker =
        ascii(
            CanonicalGameplayRegionRedisKeys.pendingMovement(
                identity.tenantId(), identity.gameInstanceId(), identity.regionId()));
    assertThat(admin.hgetall(marker).isEmpty()).isEqualTo(point == Interrupted.BEFORE_THE_MARKER);
    return command;
  }

  private String openBatchState() {
    return fixture
        .dsl()
        .fetchOptional(
            "SELECT state FROM game_session_canonical_movement_batch WHERE cleared_at IS NULL")
        .map(row -> row.get("state", String.class))
        .orElse(null);
  }

  private Installation successor() throws Exception {
    admin.pexpire(ascii(regionBinding.installation().grant.key()), 0);
    return actualTransferHandoff();
  }

  /** The production restart transfer: no attested observation, a newer fence, and MOVE goes on. */
  @Test
  void aRestartedProcessTakesTheRegionOverAndKeepsRunningMoves() throws Exception {
    var original = regionBinding.installation();
    var admission = admission();
    var target = target();
    var region = OrdinaryGameplayRegionCustody.Region.of(committed.candidate().bindingIdentity());
    try (var serving =
        new OrdinaryFirstWalkRegionServing(
            asked -> asked.equals(region) ? Optional.of(original) : Optional.empty(),
            executors())) {
      var owner = commandOwner(serving::serves, Duration.ofSeconds(20));
      assertThat(owner.move(admission, target, move("north"), () -> true))
          .isEqualTo(OrdinaryGameplayCommandOwner.MoveOutcome.REGION_UNAVAILABLE);
      serving.admitted(original, target);
      assertThat(owner.move(admission, target, move("north"), () -> true))
          .isEqualTo(OrdinaryGameplayCommandOwner.MoveOutcome.APPLIED);
    }

    var transfer =
        OrdinaryFirstWalkAdmission.restartTransfer(fixture.dsl(), ownerClient, tags, CLOCK);
    admin.pexpire(ascii(original.grant.key()), 0);
    var successor =
        CanonicalGameplayRegionOwnerCompositionFixture.handoffExistingOriginal(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            original,
            sources.resolver,
            transfer,
            deadline());
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    try (var serving =
        new OrdinaryFirstWalkRegionServing(
            asked -> asked.equals(region) ? Optional.of(successor) : Optional.empty(),
            executors())) {
      serving.admitted(successor, target);
      var owner = commandOwner(serving::serves, Duration.ofSeconds(20));
      assertThat(owner.move(admission, target, move("north"), () -> true))
          .isEqualTo(OrdinaryGameplayCommandOwner.MoveOutcome.APPLIED);
    }
    verify(world, times(2)).commit(any(), any());
  }

  /** A restarted Redis that lost its last writes may still show the lease of an earlier owner. */
  @Test
  void anEarlierOwnerWhoseLeaseReappearsCannotRunAMove() throws Exception {
    var original = regionBinding.installation();
    var earlierServing = original.serving();
    var lease = ascii(original.grant.key());
    byte[] earlierLease = admin.get(lease);
    var successor = successor();
    assertThat(successor.status.executorFence()).isGreaterThan(original.status.executorFence());
    admin.set(lease, earlierLease, SetArgs.Builder.px(30_000));

    var command = queue("move north");
    var turns = new java.util.concurrent.atomic.AtomicInteger();
    try (var earlier = executor(earlierServing, turns::incrementAndGet);
        var restarted = executor(original, () -> {});
        var current = executor(successor, () -> {})) {
      // Redis says that this owner holds the region. Only the fence in PostgreSQL refuses it.
      earlier.start();
      Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> turns.get() > 5);
      assertThat(earlier.running()).isTrue();
      assertThatThrownBy(restarted::start).isInstanceOf(IllegalStateException.class);
      // The current owner lost its own lease, so it stops as well.
      current.start();
      awaitStopped(current);
    }
    assertThat(admin.get(lease)).isEqualTo(earlierLease);
    assertThat(reread(command).getExecutionOutcome()).isEqualTo("ACCEPTED");
    assertThat(openBatchState()).isNull();
    verify(world, times(0)).commit(any(), any());
  }

  @ParameterizedTest
  @EnumSource(LostRedisData.class)
  void aRedisThatLostARegionsTicksIsNotTakenOver(LostRedisData lost) throws Exception {
    var original = regionBinding.installation();
    var identity = committed.candidate().bindingIdentity();
    var meta =
        ascii(
            CanonicalGameplayRegionRedisKeys.meta(
                identity.tenantId(), identity.gameInstanceId(), identity.regionId()));
    var before = admin.hgetall(meta);
    try (var executor = executor(original, () -> {})) {
      executor.start();
      awaitOutcome(queue("move north"), "APPLIED");
    }
    byte[] intact = admin.dump(meta);
    delete(meta);
    if (lost == LostRedisData.LAST_TICK) admin.hset(meta, before);
    assertThatThrownBy(this::successor).isInstanceOf(IllegalStateException.class);
    var status = new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl());
    assertThat(status.find(original.source).orElseThrow().executorFence())
        .isEqualTo(original.status.executorFence());

    // The same store with its data intact is taken over again.
    delete(meta);
    admin.restore(meta, 0, intact);
    try (var executor = executor(successor(), () -> {})) {
      executor.start();
      awaitOutcome(queue("move north"), "APPLIED");
    }
    verify(world, times(2)).commit(any(), any());
  }

  private void delete(byte[]... keys) {
    admin.del(keys);
  }

  private enum LostRedisData {
    EVERYTHING,
    LAST_TICK
  }

  /** The durable stage outlives a lost marker, so the move is never sent a second time. */
  @Test
  void aLostPendingMarkerHoldsTheMoveInsteadOfSendingItAgain() throws Exception {
    var identity = committed.candidate().bindingIdentity();
    var meta =
        ascii(
            CanonicalGameplayRegionRedisKeys.meta(
                identity.tenantId(), identity.gameInstanceId(), identity.regionId()));
    var before = admin.hgetall(meta);
    var command = queue("move north");
    loseWorldAnswers.set(true);
    try (var executor = executor(regionBinding.installation(), () -> {})) {
      executor.start();
      Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> !worldReceipts.isEmpty());
    }
    loseWorldAnswers.set(false);
    delete(
        ascii(
            CanonicalGameplayRegionRedisKeys.pendingMovement(
                identity.tenantId(), identity.gameInstanceId(), identity.regionId())));
    delete(meta);
    admin.hset(meta, before);
    var checks = new java.util.concurrent.atomic.AtomicInteger();
    try (var executor = executor(successor(), checks::incrementAndGet)) {
      executor.start();
      Awaitility.await()
          .atMost(Duration.ofSeconds(20))
          .until(() -> !executor.running() || checks.get() > 5);
    }
    assertThat(reread(command).getExecutionOutcome()).isEqualTo("STAGED");
    verify(world, times(1)).commit(any(), any());
  }

  @Test
  void stopsWhenTheLeaseIsLostOrTheRegistrationIsRevoked() {
    var installation = regionBinding.installation();
    var registered = new AtomicBoolean(true);
    assertThatThrownBy(() -> executor(installation, () -> answer(false)).start())
        .isInstanceOf(StatusRuntimeException.class);
    try (var executor = executor(installation, () -> answer(registered.get()))) {
      executor.start();
      registered.set(false);
      awaitStopped(executor);
    }
    var launchRunning = new AtomicBoolean(true);
    try (var executor =
        executor(
            installation,
            () -> {
              if (!launchRunning.get()) {
                throw new OrdinaryFirstWalkCurrentness.NotServingException();
              }
            })) {
      executor.start();
      launchRunning.set(false);
      awaitStopped(executor);
    }
    var worldUp = new AtomicBoolean(false);
    var unanswered = new java.util.concurrent.atomic.AtomicInteger();
    try (var executor =
        executor(
            installation,
            () -> {
              if (worldUp.getAndSet(false)) return;
              unanswered.incrementAndGet();
              throw Status.UNAVAILABLE.asRuntimeException();
            })) {
      worldUp.set(true);
      executor.start();
      // An unanswered check is not a revocation, but no move runs on it either.
      var waiting = queue("move north");
      int before = unanswered.get();
      Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> unanswered.get() > before + 2);
      assertThat(executor.running()).isTrue();
      assertThat(reread(waiting).getExecutionOutcome()).isEqualTo("ACCEPTED");
      verify(world, times(0)).commit(any(), any());
    }
    try (var executor = executor(installation, () -> {})) {
      admin.pexpire(ascii(installation.grant.key()), 0);
      assertThatThrownBy(executor::start).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void leaseExpiryStopsARunningExecutorAndOtherNamespacesRefuse() {
    var installation = regionBinding.installation();
    try (var executor = executor(installation, () -> {})) {
      executor.start();
      admin.pexpire(ascii(installation.grant.key()), 0);
      awaitStopped(executor);
    }
    assertThatThrownBy(() -> executor("dev", installation, () -> {}))
        .hasMessageContaining("only in playable-dev");
    verify(world, times(0)).commit(any(), any());
  }

  /** World's registration and the open issuer are controlled; each executor is the real one. */
  private OrdinaryFirstWalkRegionExecutors executors() {
    return new OrdinaryFirstWalkRegionExecutors(
        asked -> mock(FirstWalkInstanceSourceCodec.Identity.class),
        registration -> {},
        this::executor);
  }

  private OrdinaryFirstWalkRegionExecutor executor(
      Installation installation, Runnable requireRegistration) {
    return executor("playable-dev", installation, requireRegistration);
  }

  private OrdinaryFirstWalkRegionExecutor executor(
      String namespace, Installation installation, Runnable requireRegistration) {
    movement = new CanonicalMovementExecutor(new CanonicalMovementRootRepository(fixture.dsl()));
    var receiving = new CanonicalMovementReceivingOwner("test", reader(), movement, planner, world);
    return new OrdinaryFirstWalkRegionExecutor(
        namespace,
        installation,
        receiving,
        new CanonicalMovementReceiptRecoveryOwner(batches, world, receiving::forget),
        batches,
        commands,
        builtInParser(),
        requireRegistration,
        Duration.ofMillis(100),
        CLOCK);
  }

  private static TextCommandParser builtInParser() {
    try {
      return BeanUtils.instantiateClass(TextCommandParser.class.getDeclaredConstructor());
    } catch (NoSuchMethodException missing) {
      throw new AssertionError(missing);
    }
  }

  private OrdinaryGameplayCommandOwner commandOwner(
      java.util.function.Predicate<UUID> serving, Duration wait) {
    return new OrdinaryGameplayCommandOwner(
        commands, serving, null, target -> Map.of(), wait, CLOCK);
  }

  private static net.firedevops.firemud.gamesession.command.text.TextCommand move(
      String direction) {
    return builtInParser().parse("move " + direction);
  }

  private OrdinaryGameplayAdmissionOwner.VerifiedAdmission admission() {
    var identity = committed.candidate().bindingIdentity();
    var admission = mock(OrdinaryGameplayAdmissionOwner.VerifiedAdmission.class);
    when(admission.accountId()).thenReturn(identity.accountId());
    when(admission.regionId()).thenReturn(identity.regionId());
    when(admission.regionEpoch()).thenReturn(identity.regionEpoch().longValueExact());
    when(admission.playableStateScope()).thenReturn(identity.playableStateScope());
    when(admission.originalTransitionId()).thenReturn(fixture.transitionId());
    when(admission.finalSessionSha256())
        .thenReturn(committed.finalReceipt().orElseThrow().finalSessionSha256());
    return admission;
  }

  private CanonicalPlayableTarget target() {
    var identity = committed.candidate().bindingIdentity();
    var retained = committed.candidate().targetEvidence();
    var target = mock(CanonicalPlayableTarget.class);
    when(target.gameSessionTenantId()).thenReturn(retained.gameSessionTenantId());
    when(target.gameInstanceId()).thenReturn(identity.runtimeGameInstanceId());
    when(target.worldSlug()).thenReturn(retained.worldSlug());
    when(target.realmSlug()).thenReturn(retained.realmSlug());
    when(target.pointerVersion()).thenReturn(retained.pointerVersion());
    return target;
  }

  private GameplayCommand queue(String text) {
    var identity = committed.candidate().bindingIdentity();
    var target = committed.candidate().targetEvidence();
    var command = new GameplayCommand();
    command.setCommandId("move-" + UUID.randomUUID());
    command.setCommandName("MOVE");
    command.setCommandText(text);
    command.setSanitizedCommandText(text);
    command.setTenantId(target.gameSessionTenantId());
    command.setGameInstanceId(identity.runtimeGameInstanceId());
    command.setSessionId(0L);
    command.setAccountUuid(identity.accountId());
    command.setRegionId(identity.regionId().toString());
    command.setRegionEpoch(identity.regionEpoch().longValueExact());
    command.setPlayableStateScope(identity.playableStateScope());
    command.setWorldSlug(target.worldSlug());
    command.setRealmSlug(target.realmSlug());
    command.setPointerVersion(target.pointerVersion());
    command.setExecutionOutcome("ACCEPTED");
    command.setGameplayResult("PENDING");
    command.setAcceptedAt(Instant.ofEpochMilli(CLOCK.millis()));
    command.setOriginalMoveTransitionId(fixture.transitionId());
    command.setOriginalMoveFinalSessionSha256(
        committed.finalReceipt().orElseThrow().finalSessionSha256());
    return commands.save(command);
  }

  private GameplayCommand reread(GameplayCommand command) {
    return commands
        .findByTenantIdAndGameInstanceIdAndCommandId(
            command.getTenantId(), command.getGameInstanceId(), command.getCommandId())
        .orElseThrow();
  }

  private void awaitOutcome(GameplayCommand command, String outcome) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(() -> assertThat(reread(command).getExecutionOutcome()).isEqualTo(outcome));
  }

  /** World's own answer for a registration that is, or no longer is, current. */
  private static void answer(boolean current) {
    if (!current) throw Status.FAILED_PRECONDITION.asRuntimeException();
  }

  private static void awaitStopped(OrdinaryFirstWalkRegionExecutor executor) {
    Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> !executor.running());
  }
}
