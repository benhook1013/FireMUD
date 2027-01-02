package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.CommandIntake;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.Observation;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.region.RegionCommands.Source;
import net.firedevops.firemud.gamesession.region.RegionIntake.Input;
import net.firedevops.firemud.gamesession.region.RegionIntake.Reply;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RegionPlayerCommandsTest {
  private static final Address FIRST_SOCKET = new Address(REGION, "front", HOLDER_A);
  private static final Address SECOND_SOCKET = new Address(REGION, "front", HOLDER_B);
  private final AtomicReference<HolderEvidence> missing =
      new AtomicReference<>(HolderEvidence.NOT_SERVED);
  private final RegionConnections connections =
      new RegionConnections("front", ignored -> missing.get(), ignored -> {});
  private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(3);
  private final AtomicBoolean waiting = new AtomicBoolean();
  private final AtomicBoolean served = new AtomicBoolean(true);
  private final RegionPlayerLook look = mock(RegionPlayerLook.class);
  private final BlockingQueue<Input> saved = new LinkedBlockingQueue<>();
  private final BlockingQueue<TextCommandInterpretationResult> replies =
      new LinkedBlockingQueue<>();

  @AfterEach
  void close() throws Exception {
    workers.shutdownNow();
    assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  private RegionPlayerCommands open(Address address, RegionIntake.Store store) {
    return open(address, store, () -> EIGHT);
  }

  private RegionPlayerCommands open(
      Address address, RegionIntake.Store store, Supplier<RegionOwner> refresh) {
    var player =
        FIRST.getPlayer().toBuilder().setSessionId(address.holder().getSessionId()).build();
    var commands =
        new RegionPlayerCommands(
            new RegionPlayerCommands.Binding(address, player, 101, 0, 1, 1000),
            SEVEN,
            served::get,
            waiting::get,
            new RegionIntake(connections::serves, store, workers, 100),
            look,
            workers,
            refresh);
    connections.open(commands);
    return commands;
  }

  @Test
  void statusExpiryAnswersOnceAndLateCompletionLeavesReplacementPending() throws Exception {
    var timer = mock(ScheduledExecutorService.class);
    var immediate = new LinkedBlockingQueue<Runnable>();
    org.mockito.Mockito.doAnswer(
            call -> {
              immediate.add(call.getArgument(0));
              return null;
            })
        .when(timer)
        .execute(any(Runnable.class));
    var expirations = new LinkedBlockingQueue<Runnable>();
    when(timer.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenAnswer(call -> {
          expirations.add(call.getArgument(0));
          return null;
        });
    var started = new LinkedBlockingQueue<Thread>();
    var first = new CompletableFuture<net.firedevops.firemud.entitymanagement.v1.HealthValue>();
    var next = new CompletableFuture<net.firedevops.firemud.entitymanagement.v1.HealthValue>();
    var calls = new AtomicInteger();
    var player =
        FIRST.getPlayer().toBuilder().setSessionId(FIRST_SOCKET.holder().getSessionId()).build();
    var commands =
        new RegionPlayerCommands(
            new RegionPlayerCommands.Binding(FIRST_SOCKET, player, 101, 0, 1, 1000),
            SEVEN,
            served::get,
            waiting::get,
            new RegionIntake(connections::serves, this::save, workers, 100),
            look,
            timer,
            () -> EIGHT,
            (ignoredPlayer, owner, deadline) -> {
              var completion = calls.getAndIncrement() == 0 ? first : next;
              started.add(Thread.currentThread());
              return completion.join();
            });
    var status = new TextCommand(TextCommandType.STATUS, List.of(), "status");
    var value =
        net.firedevops.firemud.entitymanagement.v1.HealthValue.newBuilder()
            .setCurrent(10)
            .setMaximum(10)
            .build();
    try {
      assertThat(commands.receive(status, replies::add)).isTrue();
      var firstThread = started.poll(4, TimeUnit.SECONDS);
      assertThat(firstThread).isNotNull();
      expirations.remove().run();
      assertThat(replies.poll(4, TimeUnit.SECONDS).commandResult().errorCode())
          .isEqualTo("ACTOR_STATE_UNAVAILABLE");

      assertThat(commands.receive(status, replies::add)).isTrue();
      var nextThread = started.poll(4, TimeUnit.SECONDS);
      assertThat(nextThread).isNotNull();
      first.complete(value);
      firstThread.join(4000);
      assertThat(firstThread.isAlive()).isFalse();
      assertThat(replies).isEmpty();

      assertThat(commands.receive(status, replies::add)).isTrue();
      immediate.remove().run();
      assertThat(replies.poll(4, TimeUnit.SECONDS).commandResult().errorCode()).isEqualTo("BUSY");
      expirations.remove().run();
      assertThat(replies.poll(4, TimeUnit.SECONDS).commandResult().errorCode())
          .isEqualTo("ACTOR_STATE_UNAVAILABLE");
      next.complete(value);
      nextThread.join(4000);
      assertThat(nextThread.isAlive()).isFalse();
      assertThat(replies).isEmpty();
      assertThat(calls).hasValue(2);
    } finally {
      first.complete(value);
      next.complete(value);
    }
  }

  /** What the shared read answers for each player a notice moves. Later arrivals see the last. */
  @SafeVarargs
  private void arrivals(Function<RegionPlayerLook.Arrival, RegionPlayerLook.View>... views) {
    var next = new AtomicInteger();
    when(look.postMoveLookEnabled()).thenReturn(true);
    when(look.arrivals(any()))
        .thenAnswer(call -> {
          List<RegionPlayerLook.Arrival> players = call.getArgument(0);
          var deadline = io.grpc.Deadline.after(1, TimeUnit.SECONDS);
          return players.stream()
              .map(player -> {
                var view = views[Math.min(next.getAndIncrement(), views.length - 1)];
                return new RegionPlayerLook.Arriving(
                    deadline,
                    CompletableFuture.supplyAsync(
                        () -> Optional.of(view.apply(player)), Thread::startVirtualThread));
              })
              .toList();
        });
  }

  private List<Optional<Reply>> save(List<Input> inputs) {
    saved.addAll(inputs);
    return inputs.stream()
        .map(i ->
            Optional.of(
                new Reply(
                    Admission.ACCEPT,
                    Optional.of(new RegionIntake.Outcome(State.WAITING, "", Optional.empty(), 10)),
                    "",
                    0)))
        .toList();
  }

  private Input take() throws Exception {
    var input = saved.poll(4, TimeUnit.SECONDS);
    assertThat(input).isNotNull();
    return input;
  }

  private static TextCommand step(String direction) {
    return new TextCommand(TextCommandType.MOVE, List.of(direction), direction);
  }

  private static Notice notice(Result... results) {
    return new Notice(
        UUID.randomUUID().toString(), RecipientKind.CONNECTION, "front", List.of(results));
  }

  private static Result applied(Input input, long room) {
    return applied(input, room, input.command().getSessionSequence());
  }

  private static Result applied(Input input, long room, long version) {
    return new Result(
        Optional.of(FIRST_SOCKET),
        input.command().getCommandId(),
        State.APPLIED,
        Optional.empty(),
        "",
        Optional.of(version),
        Optional.of(room));
  }

  @Test
  void moveAndDestinationShareOneAnswerOnTheOriginalSocket() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var room = PlayerOutput.message("The grove", "message.gameplay.received");
    arrivals(arrival -> {
      var target = arrival.target();
      assertThat(target.holder()).isEqualTo(FIRST_SOCKET.holder());
      assertThat(target.postMove()).isTrue();
      assertThat(target.epoch()).isEqualTo(SEVEN.getRegionEpoch());
      assertThat(target.lastStepSequence()).isOne();
      assertThat(arrival.room()).isEqualTo(102L);
      assertThat(arrival.locale()).isEqualTo("mi");
      return new RegionPlayerLook.View(102, room, 1);
    });
    player.receive(step("north"), "mi", replies::add, () -> {});
    var done = notice(applied(take(), 102));
    assertThat(connections.deliver(done)).isTrue();
    assertThat(connections.deliver(done)).isTrue();
    assertThat(replies).hasSize(1);
    assertThat(replies.remove().outputs())
        .containsExactly(
            PlayerOutput.message("You move north.", "message.gameplay.received"), room);
    verify(look).arrivals(any());
  }

  @Test
  void everyoneOneNoticeMovesSharesOneReadAndKeepsTheirOwnAnswer() throws Exception {
    var others = new LinkedBlockingQueue<TextCommandInterpretationResult>();
    var first = open(FIRST_SOCKET, this::save);
    first.receive(step("north"), "mi", replies::add, () -> {});
    var north = take();
    var second = open(SECOND_SOCKET, this::save);
    second.receive(step("south"), others::add);
    var south = take();
    var room = PlayerOutput.message("The grove", "message.gameplay.received");
    arrivals(
        arrival -> new RegionPlayerLook.View(102, room, 1),
        arrival -> {
          throw new IllegalStateException("No view");
        });
    var moved =
        new Result(
            Optional.of(SECOND_SOCKET),
            south.command().getCommandId(),
            State.APPLIED,
            Optional.empty(),
            "",
            Optional.of(1L),
            Optional.of(103L));
    assertThat(connections.deliver(notice(applied(north, 102), moved))).isTrue();
    assertThat(replies.remove().outputs())
        .containsExactly(
            PlayerOutput.message("You move north.", "message.gameplay.received"), room);
    assertThat(others.remove().outputs())
        .containsExactly(PlayerOutput.message("You move south.", "message.gameplay.received"));
    verify(look)
        .arrivals(
            org.mockito.ArgumentMatchers.argThat(players ->
                players.stream()
                    .map(RegionPlayerLook.Arrival::locale)
                    .toList()
                    .equals(List.of("mi", ""))));
  }

  @Test
  void disabledAndRefusedMovesNeverReadTheDestination() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    when(look.postMoveLookEnabled()).thenReturn(false);
    player.receive(step("north"), replies::add);
    assertThat(connections.deliver(notice(applied(take(), 102)))).isTrue();
    assertThat(replies.remove().outputs())
        .containsExactly(PlayerOutput.message("You move north.", "message.gameplay.received"));
    when(look.postMoveLookEnabled()).thenReturn(true);
    player.receive(step("west"), replies::add);
    var refusal =
        new Result(
            Optional.of(FIRST_SOCKET),
            take().command().getCommandId(),
            State.REFUSED,
            Optional.empty(),
            "blocked",
            Optional.empty(),
            Optional.empty());
    assertThat(connections.deliver(notice(refusal))).isTrue();
    assertThat(replies.remove().commandResult().accepted()).isFalse();
    verify(look, never()).arrivals(any());
  }

  @Test
  void failedLateOrCorrectedLookCannotChangeOrRepeatTheMove() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var stale =
        new RegionPlayerLook.View(
            999, PlayerOutput.message("Elsewhere", "message.gameplay.received"), 1);
    var late = new CompletableFuture<RegionPlayerLook.View>();
    var lateReader = new CompletableFuture<Thread>();
    arrivals(
        offline -> {
          throw new IllegalStateException("offline");
        },
        corrected -> stale,
        slow -> {
          lateReader.complete(Thread.currentThread());
          return late.orTimeout(4, TimeUnit.SECONDS).join();
        });
    try {
      for (long room : List.of(102L, 103L, 104L)) {
        player.receive(step("north"), replies::add);
        var done = notice(applied(take(), room));
        assertThat(connections.deliver(done)).isTrue();
        assertThat(connections.deliver(done)).isTrue();
        var reply = replies.remove();
        assertThat(reply.commandResult().accepted()).isTrue();
        assertThat(reply.outputs())
            .containsExactly(PlayerOutput.message("You move north.", "message.gameplay.received"));
      }
      assertThat(replies).isEmpty();
      assertThat(saved).isEmpty();
      assertThat(late).isNotDone();
      var reader = lateReader.get(2, TimeUnit.SECONDS);
      assertThat(reader.isAlive()).isTrue();
      var arrival =
          new RegionPlayerLook.View(
              104, PlayerOutput.message("Arrival", "message.gameplay.received"), 3);
      assertThat(late.complete(arrival)).isTrue();
      assertThat(reader.join(Duration.ofSeconds(2))).isTrue();
      assertThat(replies).isEmpty();
      assertThat(saved).isEmpty();
    } finally {
      late.complete(stale);
    }
  }

  @Test
  void twoQuickMovesKeepOrderAndSuppressTheSupersededRoomEvenOnNoticeRetry() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var output = new LinkedBlockingQueue<Supplier<RegionPlayerCommands.Prepared>>();
    RegionPlayerCommands.QueuedAnswer socket = output::add;
    var room = PlayerOutput.message("Arrival", "message.gameplay.received");
    arrivals(arrival -> new RegionPlayerLook.View(103, room, 2));
    player.receive(step("north"), socket);
    player.receive(step("east"), socket);
    var first = notice(applied(take(), 102));
    var last = notice(applied(take(), 103));
    assertThat(connections.deliver(last)).isFalse();
    assertThat(output).isEmpty();
    assertThat(connections.deliver(first)).isTrue();
    assertThat(output.remove().get().atWrite().outputs())
        .containsExactly(PlayerOutput.message("You move north.", "message.gameplay.received"));
    verify(look, never()).arrivals(any());
    assertThat(connections.deliver(last)).isTrue();
    assertThat(connections.deliver(first)).isTrue();
    assertThat(output).hasSize(1);
    assertThat(output.remove().get().atWrite().outputs())
        .containsExactly(PlayerOutput.message("You move east.", "message.gameplay.received"), room);
    verify(look).arrivals(any());
  }

  @Test
  void aNewerNoticeWhileTheWriterWaitsForTheSocketHidesThePreparedRoom() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var output = new LinkedBlockingQueue<Supplier<RegionPlayerCommands.Prepared>>();
    RegionPlayerCommands.QueuedAnswer socket = output::add;
    var room = PlayerOutput.message("First room", "message.gameplay.received");
    arrivals(arrival -> new RegionPlayerLook.View(102, room, 1));
    player.receive(step("north"), socket);
    player.receive(step("east"), socket);
    assertThat(connections.deliver(notice(applied(take(), 102)))).isTrue();
    var prepared = output.remove().get();
    assertThat(prepared.atWrite().outputs()).hasSize(2);
    assertThat(connections.deliver(notice(applied(take(), 103)))).isTrue();
    assertThat(prepared.atWrite().outputs())
        .containsExactly(PlayerOutput.message("You move north.", "message.gameplay.received"));
  }

  @Test
  void lookAfterCommitWaitsForTheNoticeButNotTheNextPacedMove() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var room = PlayerOutput.message("North room", "message.gameplay.received");
    var ready = new CountDownLatch(1);
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          ready.countDown();
          return new RegionPlayerLook.View(102, room, 1);
        });
    player.receive(step("north"), replies::add);
    player.receive(step("east"), replies::add);
    var north = take();
    take();
    player.receive(new TextCommand(TextCommandType.LOOK, List.of(), "look"), replies::add);
    assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
    assertThat(replies.poll(100, TimeUnit.MILLISECONDS)).isNull();
    assertThat(connections.deliver(notice(applied(north, 102)))).isTrue();
    assertThat(replies.remove().outputs())
        .containsExactly(PlayerOutput.message("You move north.", "message.gameplay.received"));
    assertThat(replies.poll(1, TimeUnit.SECONDS).outputs()).containsExactly(room);
    verify(look).attempt(any(), anyLong(), any(), any(), any());
  }

  @Test
  void aSkippedLockLostReplyAndNewOwnerKeepTheSameIdAndTypedOrder() throws Exception {
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    var commands =
        open(
            FIRST_SOCKET,
            inputs -> {
              saved.addAll(inputs);
              return switch (attempts.incrementAndGet()) {
                case 1 -> List.of(Optional.empty());
                case 2 -> throw new IllegalStateException("Lost reply");
                case 3 ->
                    List.of(Optional.of(new Reply(Admission.NOT_OWNER, Optional.empty(), "", 0)));
                default ->
                    inputs.stream()
                        .map(i ->
                            Optional.of(
                                new Reply(
                                    Admission.REPEATED,
                                    Optional.of(
                                        new RegionIntake.Outcome(
                                            State.APPLIED, "", Optional.of(2L), 10)),
                                    "RETURN_EXISTING",
                                    0)))
                        .toList();
              };
            });
    commands.receive(step("north"), replies::add);
    var original = take();
    commands.receive(step("east"), replies::add);
    assertThat(original.command().getSessionSequence()).isOne();
    assertThat(UUID.fromString(original.command().getCommandId()).version()).isEqualTo(7);
    assertThat(original.command().getContentFingerprint())
        .isEqualTo(CommandIntake.fingerprint(RegionIntake.normalize("north")));
    assertThat(take()).isEqualTo(original);
    assertThat(take()).isEqualTo(original);
    assertThat(take().command())
        .isEqualTo(original.command().toBuilder().setExpectedOwner(EIGHT).build());
    var east = take().command();
    assertThat(east.getSessionSequence()).isEqualTo(2);
    assertThat(east.getCommandId()).isNotEqualTo(original.command().getCommandId());
    assertThat(east.getExpectedOwner()).isEqualTo(EIGHT);
    assertThat(replies).isEmpty();
    var done = notice(applied(original, 102));
    assertThat(connections.deliver(done)).isTrue();
    assertThat(connections.deliver(done)).isTrue();
    assertThat(replies).hasSize(1);
  }

  @Test
  void aPathBreakDuringOwnerLookupChangesOnlySubsequentSteps() throws Exception {
    var lookup = new CountDownLatch(1);
    var nextOwner = new CompletableFuture<RegionOwner>();
    var commands =
        open(
            FIRST_SOCKET,
            inputs -> {
              if (inputs.getFirst().command().getExpectedOwner().equals(SEVEN)) {
                saved.addAll(inputs);
                return List.of(
                    Optional.of(new Reply(Admission.NOT_OWNER, Optional.empty(), "", 0)));
              }
              return save(inputs);
            },
            () -> {
              lookup.countDown();
              return nextOwner.orTimeout(4, TimeUnit.SECONDS).join();
            });

    assertThat(commands.receive(step("north"), replies::add)).isTrue();
    var first = take().command();
    try {
      assertThat(lookup.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(first.getPathNumber()).isOne();
      assertThat(first.getExpectedOwner()).isEqualTo(SEVEN);
      var broken =
          new Result(
              Optional.of(FIRST_SOCKET),
              "",
              State.NOT_APPLIED,
              Optional.of(1L),
              "PATH_BROKEN",
              Optional.empty(),
              Optional.empty());
      assertThat(connections.deliver(notice(broken))).isTrue();
      assertThat(commands.receive(step("east"), replies::add)).isTrue();
    } finally {
      nextOwner.complete(EIGHT);
    }
    assertThat(take().command()).isEqualTo(first.toBuilder().setExpectedOwner(EIGHT).build());
    var second = take().command();
    assertThat(second.getPathNumber()).isEqualTo(2);
    assertThat(second.getSessionSequence()).isEqualTo(2);
    assertThat(second.getExpectedOwner()).isEqualTo(EIGHT);
    assertThat(replies).isEmpty();
  }

  @Test
  void anAcceptedStepSurvivesTemporaryLossAndNewMovesGetBusyDuringBackoff() throws Exception {
    var firstAttempt = new AtomicBoolean(true);
    var player =
        open(
            FIRST_SOCKET,
            inputs -> {
              if (firstAttempt.getAndSet(false)) {
                served.set(false);
                saved.addAll(inputs);
                return List.of(Optional.empty());
              }
              return save(inputs);
            });
    player.receive(step("north"), replies::add);
    var accepted = take();
    assertThat(saved.poll(120, TimeUnit.MILLISECONDS)).isNull();
    waiting.set(true);
    served.set(true);
    assertThat(player.receive(step("south"), replies::add)).isTrue();
    assertThat(replies.poll(2, TimeUnit.SECONDS).commandResult().accepted()).isFalse();
    assertThat(take()).isEqualTo(accepted);
  }

  @Test
  void anAbortedTransferCanReopenItsOriginalAddress() throws Exception {
    var original = open(FIRST_SOCKET, this::save);
    original.receive(step("north"), replies::add);
    var pending = notice(applied(take(), 102));
    connections.stopOutput(FIRST_SOCKET);
    assertThat(connections.deliver(pending)).isFalse();
    assertThat(original.served()).isFalse();

    var reopened = open(FIRST_SOCKET, this::save);
    assertThat(connections.probe(FIRST_SOCKET)).isEqualTo(HolderEvidence.SERVED);
    reopened.receive(step("east"), replies::add);
    assertThat(connections.deliver(notice(applied(take(), 103)))).isTrue();
    assertThat(replies).hasSize(1);
  }

  @Test
  void aCompletedTransferReleasesTheOldCallbackWithoutATeardown() {
    var old = mock(RegionPlayerCommands.class);
    when(old.address()).thenReturn(FIRST_SOCKET);
    when(old.served()).thenReturn(true);
    connections.open(old);
    connections.stopOutput(FIRST_SOCKET);
    var successor = open(SECOND_SOCKET, this::save);
    missing.set(HolderEvidence.REPLACED);
    connections.stopOutput(FIRST_SOCKET);
    assertThat(connections.probe(FIRST_SOCKET)).isEqualTo(HolderEvidence.REPLACED);
    verify(old).stop();
    assertThat(successor.served()).isTrue();
  }

  @Test
  void transferMovesOnlyTheBrokenPathToTheSuccessor() throws Exception {
    var one = open(FIRST_SOCKET, this::save);
    one.receive(step("north"), replies::add);
    var pending = take();
    connections.stopOutput(FIRST_SOCKET);
    var next = open(SECOND_SOCKET, this::save);
    var failed =
        new Result(
            Optional.of(FIRST_SOCKET),
            pending.command().getCommandId(),
            State.REFUSED,
            Optional.of(1L),
            "blocked",
            Optional.empty(),
            Optional.empty());
    var path =
        new Result(
            Optional.of(SECOND_SOCKET),
            "",
            State.NOT_APPLIED,
            Optional.of(1L),
            "PATH_BROKEN",
            Optional.empty(),
            Optional.empty());
    var change = notice(failed, path);
    assertThat(connections.probe(FIRST_SOCKET)).isEqualTo(HolderEvidence.NOT_SERVED);
    assertThat(one.result(failed, null)).isFalse();
    assertThat(connections.deliver(change)).isFalse();
    assertThat(replies).isEmpty();
    next.receive(step("east"), replies::add);
    var second = take().command();
    assertThat(second.getPathNumber()).isEqualTo(2);
    assertThat(second.getBindingGeneration()).isEqualTo(HOLDER_B.getBindingGeneration());
    assertThat(second.getSessionSequence()).isOne();
    missing.set(HolderEvidence.REPLACED);
    assertThat(connections.deliver(change)).isTrue();
    assertThat(replies).isEmpty();
    next.receive(step("south"), replies::add);
    assertThat(take().command().getPathNumber()).isEqualTo(2);
  }

  @Test
  void aSlowMoveGivesOneProgressNoticeAndOnlyTheTickAnswersIt() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var progress = new LinkedBlockingQueue<String>();
    player.receive(step("north"), "en", replies::add, () -> progress.add("fast"));
    assertThat(connections.deliver(notice(applied(take(), 102)))).isTrue();
    assertThat(replies.remove().commandResult().accepted()).isTrue();

    player.receive(step("north"), "en", replies::add, () -> progress.add("north"));
    player.receive(step("east"), "en", replies::add, () -> progress.add("east"));
    var north = take();
    var east = take();
    var other = open(SECOND_SOCKET, this::save);
    other.receive(step("south"), "en", replies::add, () -> progress.add("gone"));
    take();
    connections.stopOutput(SECOND_SOCKET);

    assertThat(progress.poll(6, TimeUnit.SECONDS)).isEqualTo("north");
    assertThat(replies).isEmpty();
    assertThat(progress.poll(200, TimeUnit.MILLISECONDS)).isNull();
    assertThat(saved).isEmpty();
    var late = notice(applied(north, 103), applied(east, 104));
    assertThat(connections.deliver(late)).isTrue();
    assertThat(connections.deliver(late)).isTrue();
    assertThat(replies).hasSize(2).allMatch(r -> r.commandResult().accepted());
    assertThat(progress).isEmpty();
  }

  @Test
  void aStoppedSocketNeedsProofThatTheSessionEnded() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    player.receive(step("north"), replies::add);
    var result = notice(applied(take(), 102));
    connections.stopOutput(FIRST_SOCKET);
    assertThat(connections.deliver(result)).isFalse();
    missing.set(HolderEvidence.NO_REPLY);
    assertThat(connections.deliver(result)).isFalse();
    missing.set(HolderEvidence.GONE);
    assertThat(connections.deliver(result)).isTrue();
    assertThat(replies).isEmpty();
  }

  @Test
  void aNumberedRefusalWaitsForTheEarlierNoticeToReserveOutput() throws Exception {
    var player =
        open(
            FIRST_SOCKET,
            inputs -> {
              if (inputs.getFirst().command().getSessionSequence() != 2) return save(inputs);
              saved.addAll(inputs);
              return List.of(
                  Optional.of(
                      new Reply(
                          Admission.EARLIER_STEP_FAILED,
                          Optional.empty(),
                          "EARLIER_STEP_FAILED",
                          1)));
            });
    player.receive(step("north"), replies::add);
    var north = take();
    player.receive(step("east"), replies::add);
    assertThat(take().command().getPathNumber()).isOne();
    // The third save can only start once the second admission has settled.
    player.receive(step("south"), replies::add);
    var south = take();
    var later = notice(applied(south, 103));
    assertThat(connections.deliver(later)).isFalse();
    assertThat(replies).isEmpty();
    var failed =
        notice(
            new Result(
                Optional.of(FIRST_SOCKET),
                north.command().getCommandId(),
                State.REFUSED,
                Optional.of(1L),
                "blocked",
                Optional.empty(),
                Optional.empty()));
    assertThat(connections.deliver(failed)).isTrue();
    assertThat(connections.deliver(failed)).isTrue();
    assertThat(connections.deliver(later)).isTrue();
    assertThat(replies)
        .extracting(answer -> answer.commandResult().errorCode())
        .containsExactly("MOVE_NOT_APPLIED", "EARLIER_STEP_FAILED", null);
  }

  @Test
  void aFailedWriteRetriesOnlyTheUnansweredResult() throws Exception {
    var commands = open(FIRST_SOCKET, this::save);
    var available = new AtomicBoolean(false);
    commands.receive(step("north"), replies::add);
    commands.receive(step("east"), answer -> available.get() && replies.add(answer));
    var both = notice(applied(take(), 102), applied(take(), 103));
    assertThat(connections.deliver(both)).isFalse();
    assertThat(replies).hasSize(1);
    available.set(true);
    assertThat(connections.deliver(both)).isTrue();
    assertThat(replies).hasSize(2);
    var service =
        new Result(
            Optional.empty(),
            "id",
            State.APPLIED,
            Optional.empty(),
            "",
            Optional.empty(),
            Optional.empty());
    assertThat(
            connections.deliver(
                new Notice(
                    "notice",
                    RecipientKind.SERVICE,
                    "entity-management-service",
                    List.of(service))))
        .isFalse();
  }

  @Test
  void aLaterMoveCannotPassAValidatedLookAtTheWrite() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var view = PlayerOutput.message("Room 101", "message.gameplay.received");
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenReturn(new RegionPlayerLook.View(101, view, 0));
    var writing = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    var order = new LinkedBlockingQueue<String>();
    player.receive(
        new TextCommand(TextCommandType.LOOK, List.of(), "look"),
        answer -> {
          writing.countDown();
          release.orTimeout(5, TimeUnit.SECONDS).join();
          return order.add(answer.commandResult().accepted() ? "look" : "refused");
        });
    var delivered = new CompletableFuture<Boolean>();
    try {
      assertThat(writing.await(2, TimeUnit.SECONDS)).isTrue();
      player.receive(step("north"), answer -> order.add("move"));
      var move = applied(take(), 102);
      var sender = Thread.startVirtualThread(() -> delivered.complete(player.result(move, null)));
      org.awaitility.Awaitility.await()
          .atMost(2, TimeUnit.SECONDS)
          .until(() -> sender.getState() == Thread.State.BLOCKED || delivered.isDone());
    } finally {
      release.complete(null);
    }
    assertThat(delivered.get(2, TimeUnit.SECONDS)).isTrue();
    assertThat(order).containsExactly("look", "move");
  }

  @Test
  void blockedLooksDoNotConsumeTheIntakeWorkers() throws Exception {
    var started = new CountDownLatch(3);
    var release = new CountDownLatch(1);
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          started.countDown();
          assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
          return RegionPlayerLook.Pending.STOPPED;
        });
    var player = open(FIRST_SOCKET, this::save);
    try {
      for (int i = 0; i < 3; i++)
        player.receive(new TextCommand(TextCommandType.LOOK, List.of(), "look"), replies::add);
      assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
      player.receive(step("north"), replies::add);
      assertThat(saved.poll(1, TimeUnit.SECONDS)).isNotNull();
    } finally {
      release.countDown();
    }
  }

  @Test
  void laterSavesDoNotSpendTheQueryBudgetOfAnEarlierLook() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var checks = new LinkedBlockingQueue<Long>();
    var answer = new CompletableFuture<TextCommandInterpretationResult>();
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          long hint = call.getArgument(1);
          checks.add(hint);
          return hint == 101
              ? RegionPlayerLook.Pending.WAIT
              : new RegionPlayerLook.View(
                  102, PlayerOutput.message("Room 102", "message.gameplay.received"), 1);
        });
    player.receive(step("north"), replies::add);
    var north = take();
    player.receive(new TextCommand(TextCommandType.LOOK, List.of(), "look"), answer::complete);
    assertThat(checks.poll(1, TimeUnit.SECONDS)).isEqualTo(101L);
    // Wait for each group to reach the store so these really are separate saves.
    for (int i = 0; i < 12; i++) {
      player.receive(step("east"), replies::add);
      assertThat(take().command().getSessionSequence()).isEqualTo(2L + i);
    }
    assertThat(connections.deliver(notice(applied(north, 102)))).isTrue();
    assertThat(answer.get(1, TimeUnit.SECONDS).commandResult().accepted()).isTrue();
    // After the first check, only the original save (if it was in flight) and finish matter.
    assertThat(checks).hasSizeLessThanOrEqualTo(2).endsWith(102L);
  }

  @Test
  void inheritedFinishCanLeaveOurOwnStepPacedOnTheLastSnapshot() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var checks = new java.util.concurrent.atomic.AtomicInteger();
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call ->
            checks.incrementAndGet() < 6
                ? RegionPlayerLook.Pending.WAIT_INHERITED
                : new RegionPlayerLook.View(
                    102, PlayerOutput.message("Room 102", "message.gameplay.received"), 0));
    player.receive(step("north"), replies::add);
    take();
    player.receive(new TextCommand(TextCommandType.LOOK, List.of(), "look"), replies::add);
    assertThat(replies.poll(3, TimeUnit.SECONDS).commandResult().accepted()).isTrue();
    assertThat(checks).hasValue(6);
  }

  @ParameterizedTest
  @CsvSource({"0, false", "1, false", "2, true"})
  void matchingRoomRequiresCoverageOfEveryInterveningNotice(long finishedThrough, boolean accepted)
      throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var snapshot = PlayerOutput.message("Snapshot", "message.gameplay.received");
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          started.countDown();
          assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
          return new RegionPlayerLook.View(101, snapshot, finishedThrough);
        });
    // Both inputs and their notices are local fixtures. Location versions are
    // deliberately unrelated to the binding's sequence numbers 1 and 2.
    player.receive(step("north"), replies::add);
    player.receive(step("south"), replies::add);
    var first = applied(take(), 102, 41);
    var second = applied(take(), 101, 42);
    var answer = new CompletableFuture<TextCommandInterpretationResult>();
    player.receive(new TextCommand(TextCommandType.LOOK, List.of(), "look"), answer::complete);
    try {
      assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(connections.deliver(notice(first, second))).isTrue();
      assertThat(replies).hasSize(2);
      assertThat(answer).isNotDone();
    } finally {
      release.countDown();
    }
    var result = answer.get(1, TimeUnit.SECONDS);
    assertThat(result.commandResult().accepted()).isEqualTo(accepted);
    if (accepted) assertThat(result.outputs()).containsExactly(snapshot);
    else {
      assertThat(result.commandResult().errorCode()).isEqualTo("STEP_UNDER_WAY");
      assertThat(result.outputs()).doesNotContain(snapshot);
    }
    verify(look).attempt(any(), anyLong(), any(), any(), any());
  }

  @ParameterizedTest
  @CsvSource({"1, false, false", "1, true, true", "2, false, true"})
  void aHeldInventoryNeverHidesALaterItemCommand(
      long finishedThrough, boolean speech, boolean accepted) throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var snapshot = PlayerOutput.message("You carry a lamp.", "message.gameplay.received");
    when(look.inventory(any(), anyLong(), any(), any()))
        .thenAnswer(call -> {
          started.countDown();
          assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
          return new RegionPlayerLook.View(101, snapshot, finishedThrough);
        });
    player.receive(new TextCommand(TextCommandType.GET, List.of("lamp"), "get lamp"), replies::add);
    var first = take();
    var answer = new CompletableFuture<TextCommandInterpretationResult>();
    player.receive(
        new TextCommand(TextCommandType.INVENTORY, List.of(), "inventory"), answer::complete);
    player.receive(
        speech
            ? new TextCommand(TextCommandType.SAY, List.of("hello"), "say hello")
            : new TextCommand(TextCommandType.DROP, List.of("lamp"), "drop lamp"),
        replies::add);
    var second = take();
    try {
      assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(connections.deliver(notice(applied(first, 101), applied(second, 101)))).isTrue();
    } finally {
      release.countDown();
    }
    var result = answer.get(1, TimeUnit.SECONDS);
    assertThat(result.commandResult().accepted()).isEqualTo(accepted);
    if (accepted) assertThat(result.outputs()).containsExactly(snapshot);
    else assertThat(result.commandResult().errorCode()).isEqualTo("STEP_UNDER_WAY");
  }

  @ParameterizedTest
  @CsvSource({"true, 0, true", "false, 0, false", "false, 1, true"})
  void examineCompletionOnlyInvalidatesAnUncoveredLook(
      boolean inventory, long finishedThrough, boolean accepted) throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var snapshot = PlayerOutput.message("The existing lamp.", "message.gameplay.received");
    org.mockito.stubbing.Answer<RegionPlayerLook.Outcome> held =
        call -> {
          started.countDown();
          assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
          return new RegionPlayerLook.View(101, snapshot, finishedThrough);
        };
    when(look.inventory(any(), anyLong(), any(), any())).thenAnswer(held);
    when(look.attempt(any(), anyLong(), any(), any(), any())).thenAnswer(held);
    var answer = new CompletableFuture<TextCommandInterpretationResult>();
    player.receive(
        inventory
            ? new TextCommand(TextCommandType.INVENTORY, List.of(), "inventory")
            : new TextCommand(TextCommandType.LOOK, List.of(), "look"),
        answer::complete);
    try {
      assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(
              player.receive(
                  new TextCommand(TextCommandType.EXAMINE, List.of("lamp"), "examine lamp"),
                  replies::add))
          .isTrue();
      var examine = take();
      assertThat(connections.deliver(notice(applied(examine, 101)))).isTrue();
    } finally {
      release.countDown();
    }
    var result = answer.get(1, TimeUnit.SECONDS);
    assertThat(result.commandResult().accepted()).isEqualTo(accepted);
    if (accepted) assertThat(result.outputs()).containsExactly(snapshot);
    else {
      assertThat(result.commandResult().errorCode()).isEqualTo("STEP_UNDER_WAY");
      assertThat(result.outputs()).doesNotContain(snapshot);
    }
  }

  /** WEAR can finish before an earlier GET, which then changes what a held read has seen. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aHeldReadNeverHidesAnEarlierItemCommandThatFinishesLater(boolean inventory)
      throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var snapshot = PlayerOutput.message("Before the lamp.", "message.gameplay.received");
    org.mockito.stubbing.Answer<RegionPlayerLook.Outcome> held =
        call -> {
          started.countDown();
          assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
          return new RegionPlayerLook.View(101, snapshot, 0);
        };
    when(look.inventory(any(), anyLong(), any(), any())).thenAnswer(held);
    when(look.attempt(any(), anyLong(), any(), any(), any())).thenAnswer(held);
    player.receive(new TextCommand(TextCommandType.GET, List.of("lamp"), "get lamp"), replies::add);
    var get = take();
    player.receive(
        new TextCommand(TextCommandType.WEAR, List.of("cloak"), "wear cloak"), replies::add);
    var wear = take();
    connections.deliver(notice(applied(wear, 101)));
    var answer = new CompletableFuture<TextCommandInterpretationResult>();
    player.receive(
        inventory
            ? new TextCommand(TextCommandType.INVENTORY, List.of(), "inventory")
            : new TextCommand(TextCommandType.LOOK, List.of(), "look"),
        answer::complete);
    try {
      assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(connections.deliver(notice(applied(get, 101), applied(wear, 101)))).isTrue();
    } finally {
      release.countDown();
    }
    var result = answer.get(1, TimeUnit.SECONDS);
    assertThat(result.commandResult().errorCode()).isEqualTo("STEP_UNDER_WAY");
    assertThat(result.outputs()).doesNotContain(snapshot);
  }

  @Test
  void anotherLooksCorrectionIsNeverCoveredByTheStepSequence() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var older = PlayerOutput.message("Older", "message.gameplay.received");
    var newer = PlayerOutput.message("Newer", "message.gameplay.received");
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          started.countDown();
          assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
          return new RegionPlayerLook.View(102, older, 0);
        })
        .thenReturn(new RegionPlayerLook.View(102, newer, 0));
    var command = new TextCommand(TextCommandType.LOOK, List.of(), "look");
    var answer = new CompletableFuture<TextCommandInterpretationResult>();
    player.receive(command, answer::complete);
    try {
      assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
      player.receive(command, replies::add);
      assertThat(replies.poll(1, TimeUnit.SECONDS).outputs()).containsExactly(newer);
      assertThat(answer).isNotDone();
    } finally {
      release.countDown();
    }
    var result = answer.get(1, TimeUnit.SECONDS);
    assertThat(result.commandResult().errorCode()).isEqualTo("STEP_UNDER_WAY");
    assertThat(result.outputs()).doesNotContain(older);
  }

  @Test
  void newerMoveBackToTheHintSupersedesADelayedRoomCorrection() throws Exception {
    checkDelayedCorrection(true);
  }

  @Test
  void expirySettlesABlockedLookOnceAndDiscardsItsLateCorrection() throws Exception {
    checkDelayedCorrection(false);
  }

  private void checkDelayedCorrection(boolean move) throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var started = new CompletableFuture<Thread>();
    var release = new CompletableFuture<Void>();
    var hints = new LinkedBlockingQueue<Long>();
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          hints.add(call.getArgument(1));
          started.complete(Thread.currentThread());
          release.join();
          return new RegionPlayerLook.View(
              102, PlayerOutput.message("Room 102", "message.gameplay.received"), 0);
        });
    var command = new TextCommand(TextCommandType.LOOK, List.of(), "look");
    player.receive(command, replies::add);
    try {
      var reader = started.get(1, TimeUnit.SECONDS);
      if (move) {
        player.receive(step("north"), ignored -> true);
        assertThat(connections.deliver(notice(applied(take(), 101)))).isTrue();
        release.complete(null);
      }
      assertThat(replies.poll(3, TimeUnit.SECONDS).commandResult().accepted()).isFalse();
      release.complete(null);
      reader.join(1000);
      assertThat(reader.isAlive()).isFalse();
      assertThat(replies).isEmpty();
      player.receive(command, replies::add);
      assertThat(replies.poll(1, TimeUnit.SECONDS).commandResult().accepted()).isTrue();
      assertThat(hints).containsExactly(101L, 101L);
    } finally {
      release.complete(null);
    }
  }

  @Test
  void manyEarlierFinishesLeaveRoomForBothRemoteReadsAndOneCorrection() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var steps = new java.util.ArrayList<Input>();
    for (int i = 0; i < 8; i++) {
      player.receive(step("north"), replies::add);
      steps.add(take());
    }
    var checks = new LinkedBlockingQueue<Long>();
    var answer = new CompletableFuture<TextCommandInterpretationResult>();
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          long hint = call.getArgument(1);
          checks.add(hint);
          return hint < 109
              ? RegionPlayerLook.Pending.WAIT
              : new RegionPlayerLook.View(
                  109, PlayerOutput.message("Room 109", "message.gameplay.received"), 8);
        });
    player.receive(new TextCommand(TextCommandType.LOOK, List.of(), "look"), answer::complete);
    for (int i = 0; i < steps.size(); i++) {
      if (i < 5) assertThat(checks.poll(1, TimeUnit.SECONDS)).isNotNull();
      assertThat(connections.deliver(notice(applied(steps.get(i), 102 + i)))).isTrue();
    }
    assertThat(answer.get(1, TimeUnit.SECONDS).commandResult().accepted()).isTrue();
    assertThat(checks).containsExactly(109L);
  }

  @Test
  void savedStepsCarryTheGamePaceAndNeverBlockTypingOrReads() throws Exception {
    var commands = open(FIRST_SOCKET, this::save);
    var observed = new LinkedBlockingQueue<Long>();
    when(look.attempt(any(), anyLong(), any(), any(), any()))
        .thenAnswer(call -> {
          var target = (RegionPlayerLook.Target) call.getArgument(0);
          observed.add(target.lastStepSequence());
          return ((long) call.getArgument(1)) == 101L
              ? RegionPlayerLook.Pending.WAIT
              : new RegionPlayerLook.View(
                  102, PlayerOutput.message("Room 102", "message.gameplay.received"), 1);
        });
    commands.receive(step("north"), replies::add);
    commands.receive(step("east"), replies::add);
    commands.receive(new TextCommand(TextCommandType.LOOK, List.of(), "look"), replies::add);
    commands.receive(step("south"), replies::add);
    var north = take();
    var east = take();
    assertThat(take().command().getSessionSequence()).isEqualTo(3);
    assertThat(east.stepDelayMs()).isEqualTo(1000);
    assertThat(commands.pace()).contains("1 second");
    assertThat(CommandTransitions.firstStepTick(11, Optional.of(10L), east.stepDelayMs(), 250))
        .isEqualTo(14);
    assertThat(observed.poll(3, TimeUnit.SECONDS)).isEqualTo(2L);
    assertThat(connections.deliver(notice(applied(north, 102)))).isTrue();
    assertThat(replies.poll(3, TimeUnit.SECONDS)).isNotNull();
    assertThat(replies.poll(3, TimeUnit.SECONDS)).isNotNull();
    assertThat(observed).isNotEmpty().containsOnly(2L);
    for (var kind : List.of(TextCommandType.HELP, TextCommandType.STATUS)) {
      assertThat(commands.receive(new TextCommand(kind, List.of(), kind.name()), replies::add))
          .isFalse();
    }
  }

  @Test
  void aLaterRefusalInTheSameNoticeLeavesTheFirstAnswerItsOwnStatus() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    for (var way : List.of("north", "east")) player.receive(step(way), replies::add);
    var first = applied(take(), 102);
    var room = PlayerOutput.message("North room", "message.gameplay.received");
    arrivals(arrival -> new RegionPlayerLook.View(102, room, 1));
    var refused =
        new Result(
            Optional.of(FIRST_SOCKET),
            take().command().getCommandId(),
            State.REFUSED,
            Optional.empty(),
            "NO_EXIT",
            Optional.empty(),
            Optional.empty());

    var tick =
        new Notice(
            "tick",
            RecipientKind.CONNECTION,
            "front",
            List.of(first, refused),
            List.of(),
            new Source("one", 1, 10));
    assertThat(connections.deliver(tick)).isTrue();

    var answer = replies.remove();
    assertThat(answer.commandResult().accepted()).isTrue();
    assertThat(answer.outputs()).hasSize(3);
    assertThat(answer.outputs().get(1)).isEqualTo(room);
    assertThat(answer.outputs().getFirst().payload().toString()).contains("You move north.");
    assertThat(answer.outputs().getLast().payload().toString()).doesNotContain("You move");
  }

  @Test
  void aRefusalBeforeStorageKeepsItsPlaceBetweenTwoAnswersOfOneNotice() throws Exception {
    var player =
        open(
            FIRST_SOCKET,
            inputs -> {
              if (inputs.getFirst().command().getSessionSequence() != 2) return save(inputs);
              saved.addAll(inputs);
              return List.of(
                  Optional.of(
                      new Reply(
                          Admission.EARLIER_STEP_FAILED,
                          Optional.empty(),
                          "EARLIER_STEP_FAILED",
                          0)));
            });
    player.receive(step("north"), replies::add);
    var north = take();
    player.receive(step("east"), replies::add);
    take();
    // The third save can only start once the second admission has settled.
    player.receive(step("south"), replies::add);
    var both =
        new Notice(
            "tick",
            RecipientKind.CONNECTION,
            "front",
            List.of(applied(north, 102), applied(take(), 103)),
            List.of(),
            new Source("one", 1, 10));

    assertThat(connections.deliver(both)).isTrue();
    assertThat(connections.deliver(both)).isTrue();

    assertThat(replies).hasSize(1);
    var output = replies.remove().outputs();
    assertThat(output).hasSize(3);
    assertThat(output.getFirst().payload().toString()).contains("You move north.");
    assertThat(output.get(1).payload().toString()).doesNotContain("You move");
    assertThat(output.getLast().payload().toString()).contains("You move south.");
  }

  @Test
  void aTickWritesOnceAndOnlyDropsBystanderLinesWhenCongested() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var busy = new AtomicBoolean();
    player.observe(replies::add, busy::get);
    var line =
        RegionalLine.newBuilder()
            .setActor("Bryn")
            .setKind("SAY")
            .setText("hello")
            .setObserver(true)
            .build();
    var crowd =
        java.util.stream.IntStream.range(0, 99)
            .mapToObj(i -> new Observation(10, i, line, List.of(FIRST_SOCKET)))
            .toList();
    player.receive(step("north"), replies::add);
    var tick =
        new Notice(
            "tick",
            RecipientKind.CONNECTION,
            "front",
            List.of(applied(take(), 102)),
            crowd,
            new Source("one", 1, 10));
    assertThat(connections.deliver(tick)).isTrue();
    assertThat(connections.deliver(tick)).isTrue();
    assertThat(replies).hasSize(1);
    var output = replies.remove().outputs();
    assertThat(output).hasSize(100);
    assertThat(output.getFirst().payload().toString()).contains("You move north.");
    busy.set(true);
    player.receive(step("south"), replies::add);
    var slow =
        new Notice(
            "slow",
            RecipientKind.CONNECTION,
            "front",
            List.of(applied(take(), 101)),
            List.of(new Observation(11, 1, line, List.of(FIRST_SOCKET))),
            new Source("one", 1, 11));
    assertThat(connections.deliver(slow)).isTrue();
    assertThat(replies.remove().outputs()).hasSize(1);
    player.outputAvailable();
    assertThat(replies).isEmpty();
    busy.set(false);
    player.outputAvailable();
    player.outputAvailable();
    assertThat(replies).hasSize(1);
    assertThat(replies.remove().outputs().getFirst().payload().toString())
        .contains("You missed some of what happened.");
    var fresh =
        new Notice(
            "fresh",
            RecipientKind.CONNECTION,
            "front",
            List.of(),
            List.of(new Observation(12, 1, line, List.of(FIRST_SOCKET))),
            new Source("one", 1, 12));
    assertThat(connections.deliver(fresh)).isTrue();
    assertThat(connections.deliver(slow)).isTrue();
    assertThat(replies).hasSize(1);
    assertThat(replies.remove().outputs()).hasSize(1);
  }

  private static Notice tick(long tick, List<Result> own, String... heard) {
    var lines = new ArrayList<Observation>();
    for (var text : heard)
      lines.add(
          new Observation(
              tick,
              lines.size(),
              RegionalLine.newBuilder()
                  .setActor("Bryn")
                  .setKind("SAY")
                  .setText(text)
                  .setObserver(true)
                  .build(),
              List.of(FIRST_SOCKET)));
    return new Notice(
        "tick" + tick, RecipientKind.CONNECTION, "front", own, lines, new Source("one", 1, tick));
  }

  private List<String> written() {
    var lines = new ArrayList<String>();
    while (!replies.isEmpty())
      replies.remove().outputs().forEach(output -> lines.add(output.payload().toString()));
    return lines;
  }

  @Test
  void aNoticeWithAGapAnswersWhatItCanAndTheRestInTypingOrder() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    for (var way : List.of("north", "east", "south")) player.receive(step(way), replies::add);
    var north = applied(take(), 102);
    var east = applied(take(), 103);
    var south = applied(take(), 104);
    var gap = tick(10, List.of(north, south));

    assertThat(connections.deliver(gap)).isFalse();
    assertThat(written()).singleElement().asString().contains("You move north.");
    assertThat(connections.deliver(gap)).isFalse();
    assertThat(replies).isEmpty();
    assertThat(connections.deliver(tick(11, List.of(east)))).isTrue();
    assertThat(connections.deliver(gap)).isTrue();
    assertThat(connections.deliver(gap)).isTrue();

    var rest = written();
    assertThat(rest).hasSize(2);
    assertThat(rest.getFirst()).contains("You move east.");
    assertThat(rest.getLast()).contains("You move south.");
  }

  @Test
  void aWaitingAnswerDoesNotLoseTheLinesThatCameWithIt() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    player.observe(replies::add, () -> false);
    for (var way : List.of("north", "east")) player.receive(step(way), replies::add);
    var north = applied(take(), 102);
    var held = tick(10, List.of(applied(take(), 103)), "first");

    assertThat(connections.deliver(held)).isFalse();
    assertThat(connections.deliver(tick(11, List.of(), "second"))).isTrue();
    assertThat(connections.deliver(tick(12, List.of(north)))).isTrue();
    assertThat(connections.deliver(held)).isTrue();

    var lines = written();
    assertThat(lines).hasSize(4);
    assertThat(lines.get(0)).contains("First.");
    assertThat(lines.get(1)).contains("Second.");
    assertThat(lines.get(2)).contains("You move north.");
    assertThat(lines.get(3)).contains("You move east.");
  }

  @Test
  void linesHeardBeforePlayHasAnsweredArriveOnceInOrder() {
    var player = open(FIRST_SOCKET, this::save);
    var first = tick(10, List.of(), "first");
    assertThat(connections.deliver(first)).isTrue();
    player.observe(replies::add, () -> false);
    assertThat(connections.deliver(tick(11, List.of(), "second"))).isTrue();
    assertThat(connections.deliver(first)).isTrue();

    var lines = written();
    assertThat(lines).hasSize(2);
    assertThat(lines.getFirst()).contains("First.");
    assertThat(lines.getLast()).contains("Second.");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void linesHeardBeforePlayThatCannotBeWrittenAreReportedAsMissed(boolean socketRefuses) {
    var player = open(FIRST_SOCKET, this::save);
    assertThat(connections.deliver(tick(10, List.of(), "first"))).isTrue();
    var refuses = new AtomicBoolean(socketRefuses);
    served.set(socketRefuses);
    player.observe(result -> !refuses.get() && replies.add(result), () -> false);
    assertThat(replies).isEmpty();
    refuses.set(false);
    served.set(true);

    player.outputAvailable();
    player.outputAvailable();

    assertThat(written()).singleElement().asString().contains("You missed some of what happened.");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void linesThatCouldNotBeWrittenArriveOnRetryOrAreReportedAsMissed(boolean overtaken) {
    var player = open(FIRST_SOCKET, this::save);
    var refuses = new AtomicBoolean(true);
    player.observe(result -> !refuses.get() && replies.add(result), () -> false);
    var first = tick(10, List.of(), "first");
    assertThat(connections.deliver(first)).isFalse();
    refuses.set(false);
    var second = tick(11, List.of(), "second");

    for (var notice : overtaken ? List.of(second, first) : List.of(first, second))
      assertThat(connections.deliver(notice)).isTrue();

    var lines = written();
    assertThat(lines).hasSize(2);
    assertThat(lines.getFirst()).contains(overtaken ? "Second." : "First.");
    assertThat(lines.getLast())
        .contains(overtaken ? "You missed some of what happened." : "Second.");
  }

  @Test
  void anOlderNoticeReadAfterANewerOneIsReportedAsMissedOnce() {
    var player = open(FIRST_SOCKET, this::save);
    player.observe(replies::add, () -> false);
    var newer = tick(11, List.of(), "second");
    var older = tick(10, List.of(), "first");

    for (var notice : List.of(newer, older, older, newer))
      assertThat(connections.deliver(notice)).isTrue();

    var lines = written();
    assertThat(lines).hasSize(2);
    assertThat(lines.getFirst()).contains("Second.");
    assertThat(lines.getLast()).contains("You missed some of what happened.");
  }

  @Test
  void aBlockedAwayUpdateNeverDelaysTheNextCommand() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var release = new CountDownLatch(1);
    var marks = new LinkedBlockingQueue<Boolean>();
    when(look.away(any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
        .thenAnswer(call -> {
          boolean value = call.getArgument(2);
          marks.add(value);
          if (value) return true;
          return release.await(10, TimeUnit.SECONDS);
        });
    player.receive(new TextCommand(TextCommandType.AFK, List.of(), "afk"), replies::add);
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("You are marked as away.");
    assertThat(marks.poll(3, TimeUnit.SECONDS)).isTrue();

    // On this thread, as the socket's reader would. The clear is still blocked when both are saved.
    player.receive(step("north"), replies::add);
    player.receive(step("east"), replies::add);
    take();
    take();
    assertThat(marks.poll(3, TimeUnit.SECONDS)).isFalse();
    assertThat(release.getCount()).isOne();
    release.countDown();
    player.receive(new TextCommand(TextCommandType.AFK, List.of("OFF"), "afk off"), replies::add);
    assertThat(text(replies.poll(3, TimeUnit.SECONDS)))
        .contains("You are no longer marked as away.");
    assertThat(marks).isEmpty();
  }

  @Test
  void speechAndItemsNeverAnswerInTheWordsOfAStep() throws Exception {
    var player =
        open(
            FIRST_SOCKET,
            inputs ->
                inputs.stream()
                    .map(i ->
                        Optional.of(new Reply(Admission.NO_PLACE, Optional.empty(), "NO_PLACE", 0)))
                    .toList());
    var say = new TextCommand(TextCommandType.SAY, List.of("hello"), "say hello");
    waiting.set(true);
    player.receive(say, replies::add);
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("You can't do that right now.");
    player.receive(step("north"), replies::add);
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("Movement is paused.");
    waiting.set(false);
    player.receive(say, replies::add);
    assertThat(text(replies.poll(3, TimeUnit.SECONDS)))
        .contains("Too many commands waiting. Try again shortly.");
  }

  @Test
  void aSixthLineAtOnceHasToWait() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var say = new TextCommand(TextCommandType.SAY, List.of("hello"), "say hello");
    for (int i = 0; i < 6; i++) assertThat(player.receive(say, replies::add)).isTrue();
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("You're talking too fast.");
    assertThat(player.receive(step("north"), replies::add)).isTrue();
    for (int i = 1; i <= 6; i++) assertThat(take().command().getSessionSequence()).isEqualTo(i);
    assertThat(replies).isEmpty();
  }

  @Test
  void offReachesTheHolderAfterTheReplyToOnWasLost() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var committed = new AtomicBoolean();
    when(look.away(any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
        .thenAnswer(call -> {
          boolean value = call.getArgument(2);
          committed.set(value);
          if (value) throw new IllegalStateException("lost reply");
          return true;
        });
    player.receive(new TextCommand(TextCommandType.AFK, List.of("ON"), "afk on"), replies::add);
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("You can't do that right now.");
    assertThat(committed).isTrue();
    player.receive(new TextCommand(TextCommandType.AFK, List.of("OFF"), "afk off"), replies::add);
    assertThat(text(replies.poll(3, TimeUnit.SECONDS)))
        .contains("You are no longer marked as away.");
    assertThat(committed).isFalse();
  }

  @Test
  void aFailedAwayAnswerDoesNotStopLaterMarks() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var marks = new LinkedBlockingQueue<Boolean>();
    var replyAttempted = new CountDownLatch(1);
    when(look.away(any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
        .thenAnswer(call -> {
          marks.add(call.getArgument(2));
          return true;
        });
    var on = new TextCommand(TextCommandType.AFK, List.of("ON"), "afk on");
    var off = new TextCommand(TextCommandType.AFK, List.of("OFF"), "afk off");
    assertThat(
            player.receive(
                on,
                ignored -> {
                  replyAttempted.countDown();
                  throw new IllegalStateException("reply failed");
                }))
        .isTrue();
    assertThat(replyAttempted.await(3, TimeUnit.SECONDS)).isTrue();
    assertThat(marks.poll(3, TimeUnit.SECONDS)).isTrue();

    assertThat(player.receive(on, replies::add)).isTrue();
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("You are marked as away.");
    assertThat(player.receive(off, replies::add)).isTrue();
    assertThat(text(replies.poll(3, TimeUnit.SECONDS)))
        .contains("You are no longer marked as away.");
    assertThat(marks.poll(3, TimeUnit.SECONDS)).isFalse();
    assertThat(marks).isEmpty();
  }

  @Test
  void aFailedAwayMarkIsAnsweredAndNeverHoldsUpTheNextCommand() throws Exception {
    var player = open(FIRST_SOCKET, this::save);
    var afk = new TextCommand(TextCommandType.AFK, List.of(), "afk");
    when(look.away(any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
        .thenThrow(new IllegalStateException("database"))
        .thenReturn(true)
        .thenReturn(false);
    assertThat(player.receive(afk, replies::add)).isTrue();
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("You can't do that right now.");
    assertThat(player.receive(afk, replies::add)).isTrue();
    assertThat(text(replies.poll(3, TimeUnit.SECONDS))).contains("You are marked as away.");
    assertThat(player.receive(step("north"), replies::add)).isTrue();
    assertThat(take().command().getSessionSequence()).isEqualTo(1);
  }

  private static String text(TextCommandInterpretationResult result) {
    assertThat(result).isNotNull();
    return result.outputs().getFirst().payload().toString();
  }

  @Test
  void linesFromAnotherRegionOrEpochAreNotTakenForOldOnes() {
    open(FIRST_SOCKET, this::save).observe(replies::add, () -> false);
    var line = RegionalLine.newBuilder().setActor("Bryn").setKind("TELL").setText("hi");
    line.setObserver(true);
    var said = line.build();
    // A TELL from a quiet region, then the first region again after its ticks started over.
    var heard = List.of(new Source("one", 1, 40), new Source("two", 1, 3), new Source("one", 2, 0));
    for (int i = 0; i < 2; i++) {
      for (var source : heard) {
        var notice =
            new Notice(
                "tell",
                RecipientKind.CONNECTION,
                "front",
                List.of(),
                List.of(new Observation(source.tick(), 0, said, List.of(FIRST_SOCKET))),
                source);
        assertThat(connections.deliver(notice)).isTrue();
      }
    }
    assertThat(replies).hasSize(3);
  }
}
