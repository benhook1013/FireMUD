package net.firedevops.firemud.gamesession.region;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.CommandIntake;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.region.RegionIntake.Input;
import net.firedevops.firemud.gamesession.region.RegionIntake.Reply;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;

/** One generation of an admitted player. No network or SQL work under the input lock. */
public final class RegionPlayerCommands {
  /** The prepared response may still lose its optional view before acquiring the socket. */
  @FunctionalInterface
  public interface Prepared {
    TextCommandInterpretationResult atWrite();
  }

  @FunctionalInterface
  public interface Answer {
    /** Check the original socket and binding at the write. False leaves the notice pending. */
    boolean write(TextCommandInterpretationResult result);

    default boolean prepare(Supplier<Prepared> response) {
      return write(response.get().atWrite());
    }
  }

  /** Reserve the socket's output position before doing any optional destination read. */
  @FunctionalInterface
  public interface QueuedAnswer extends Answer {
    @Override
    boolean prepare(Supplier<Prepared> response);

    @Override
    default boolean write(TextCommandInterpretationResult result) {
      return prepare(() -> () -> result);
    }
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Immutable player protobuf and address")
  public record Binding(
      Address address,
      PlayerExecutionContext player,
      long room,
      long lastSequence,
      long path,
      long stepDelayMs) {
    public Binding {
      var region = address.region();
      if (!region.getTenantId().equals(player.getTenantId())
          || !region.getGameInstanceId().equals(player.getGameInstanceId())
          || !address.holder().getSessionId().equals(player.getSessionId())
          || room < 1
          || lastSequence < 0
          || path < 1
          || stepDelayMs < 0) {
        throw new IllegalArgumentException("Invalid player command binding");
      }
    }
  }

  private record Step(
      ForwardedCommand command,
      String direction,
      String locale,
      Answer reply,
      Runnable reportWait,
      Deadline slowAt) {}

  private static final int MAX_OUTSTANDING = 32;
  private static final int SLOW_SECONDS = 3;
  private final Binding binding;
  private final BooleanSupplier served;
  private final BooleanSupplier waiting;
  private long retryMs = 25;
  private final RegionIntake intake;
  private final RegionPlayerLook look;
  private final ScheduledExecutorService workers;
  private final Supplier<RegionOwner> refresh;
  private final ArrayDeque<Step> unsaved = new ArrayDeque<>();
  // The only command IDs eligible for a reply. Remove on acknowledged write, never on timeout.
  private final LinkedHashMap<String, Step> unanswered = new LinkedHashMap<>();
  // Only numbered, unanswered steps can have a definite refusal without a notice.
  private final Map<String, String> refusals = new HashMap<>();
  private boolean checkingWait;
  private final Set<Read> reads = new HashSet<>();
  private final Object inputLock = new Object();
  private final Object delivery = new Object();
  private RegionOwner owner;
  private volatile boolean stopped;
  private long sequence;
  private long path;
  private long room;
  private long roomVersion;
  private long roomRevision;
  private long lastCorrectionRevision;
  private long latestAppliedSequence;
  private boolean saving;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Immutable region owner protobuf and shared command services")
  public RegionPlayerCommands(
      Binding binding,
      RegionOwner owner,
      BooleanSupplier served,
      BooleanSupplier waiting,
      RegionIntake intake,
      RegionPlayerLook look,
      ScheduledExecutorService workers,
      Supplier<RegionOwner> refresh) {
    if (!owner.getRegion().equals(binding.address().region()))
      throw new IllegalArgumentException("Wrong region");
    this.binding = binding;
    this.owner = owner;
    this.served = served;
    this.waiting = waiting;
    this.intake = intake;
    this.look = look;
    this.workers = workers;
    this.refresh = refresh;
    sequence = binding.lastSequence();
    path = binding.path();
    room = binding.room();
  }

  public Address address() {
    return binding.address();
  }

  public boolean served() {
    return !stopped && served.getAsBoolean();
  }

  boolean serves(ForwardedCommand command) {
    return binding.player().equals(command.getPlayer()) && served();
  }

  void stop() {
    stopped = true;
    synchronized (inputLock) {
      unsaved.clear();
      unanswered.clear();
      refusals.clear();
      for (var read : reads) {
        if (read.running != null) read.running.interrupt();
      }
      reads.clear();
    }
  }

  /** The ordinary parser has already canonicalized direction aliases. */
  public boolean receive(TextCommand command, Answer reply) {
    return receive(command, "", reply, () -> {});
  }

  public boolean receive(TextCommand command, String locale, Answer reply, Runnable reportWait) {
    if (!served()) return false;
    synchronized (inputLock) {
      if (stopped) return false;
      switch (command.type()) {
        case MOVE -> {
          var payload = command.directionalPayload();
          if (command.args().size() != 1 || payload.isEmpty()) {
            return immediate(reply, failure("INVALID_ARGUMENT", "Usage: MOVE <direction>"));
          }
          if (waiting.getAsBoolean())
            return immediate(reply, failure("BUSY", "Movement is paused. Try again shortly."));
          if (unanswered.size() >= MAX_OUTSTANDING || unsaved.size() >= MAX_OUTSTANDING) {
            return immediate(reply, failure("BUSY", "Too many steps waiting. Try again shortly."));
          }
          // Snapshot both values at typing time. A retry can update only the destination.
          var step =
              step(
                  payload.orElseThrow().direction(),
                  locale == null ? "" : locale,
                  reply,
                  reportWait,
                  owner,
                  path,
                  Math.incrementExact(sequence));
          sequence = step.command().getSessionSequence();
          if (unanswered.isEmpty() && !checkingWait) {
            checkingWait = true;
            workers.schedule(this::checkWait, SLOW_SECONDS, TimeUnit.SECONDS);
          }
          unanswered.put(step.command().getCommandId(), step);
          unsaved.addLast(step);
          if (!saving) {
            saving = true;
            workers.execute(this::nextGroup);
          }
        }
        case LOOK -> {
          if (!command.args().isEmpty())
            return immediate(reply, failure("INVALID_ARGUMENT", "Usage: LOOK"));
          if (reads.size() >= MAX_OUTSTANDING)
            return immediate(reply, failure("BUSY", "Too many room requests."));
          var read = new Read(reply, locale, owner.getRegionEpoch(), sequence);
          reads.add(read);
          read.wake();
          workers.schedule(read::expire, 2, TimeUnit.SECONDS);
        }
        default -> {
          return false;
        }
      }
    }
    return true;
  }

  /** One timer per connection. No more reminders until all outstanding moves are answered. */
  private void checkWait() {
    synchronized (delivery) {
      Step oldest;
      synchronized (inputLock) {
        checkingWait = false;
        if (stopped || unanswered.isEmpty()) return;
        oldest = unanswered.firstEntry().getValue();
        // A fast answer may have left a younger step at the front while the timer slept.
        long remaining = oldest.slowAt().timeRemaining(TimeUnit.NANOSECONDS);
        if (remaining > 0) {
          checkingWait = true;
          workers.schedule(this::checkWait, remaining, TimeUnit.NANOSECONDS);
          return;
        }
      }
      if (served()) oldest.reportWait().run();
    }
  }

  private boolean immediate(Answer reply, TextCommandInterpretationResult result) {
    workers.execute(() -> {
      if (served()) reply.write(result);
    });
    return true;
  }

  private Step step(
      String direction,
      String locale,
      Answer reply,
      Runnable reportWait,
      RegionOwner destination,
      long typedPath,
      long number) {
    var holder = address().holder();
    var normalized = RegionIntake.normalize(direction);
    var id = commandId();
    var command =
        ForwardedCommand.newBuilder()
            .setExpectedOwner(destination)
            .setPlayer(binding.player())
            .setCommandId(id)
            .setSessionSequence(number)
            .setBindingGeneration(holder.getBindingGeneration())
            .setFrontEndGeneration(holder.getFrontEndGeneration())
            .setPathNumber(typedPath)
            .setNormalizedRequest(normalized)
            .setContentFingerprint(CommandIntake.fingerprint(normalized))
            .build();
    return new Step(
        command,
        direction,
        locale,
        reply,
        reportWait,
        Deadline.after(SLOW_SECONDS, TimeUnit.SECONDS));
  }

  private static String commandId() {
    var random = UUID.randomUUID();
    return new UUID(
            (System.currentTimeMillis() << 16)
                | 0x7000L
                | (random.getMostSignificantBits() & 0xfffL),
            random.getLeastSignificantBits())
        .toString();
  }

  private void nextGroup() {
    List<Step> group;
    synchronized (inputLock) {
      if (unsaved.isEmpty()) {
        saving = false;
        return;
      }
      group = List.copyOf(unsaved);
    }
    submit(group, false);
  }

  private void submit(List<Step> group, boolean reroute) {
    if (stopped) return;
    try {
      if (!served()) {
        retry(group, reroute);
        return;
      }
      var updated = reroute ? refresh.get() : null;
      RegionOwner destination;
      synchronized (inputLock) {
        if (stopped) return;
        if (reroute) {
          if (updated == null
              || !updated.getRegion().equals(address().region())
              || updated.getRegionEpoch() != owner.getRegionEpoch()) {
            throw new IllegalStateException("Command route changed scope");
          }
          owner = updated;
        }
        destination = owner;
      }
      var inputs =
          group.stream()
              .map(step ->
                  Input.move(
                      step.command().toBuilder().setExpectedOwner(destination).build(),
                      binding.stepDelayMs()))
              .toList();
      intake
          .submit(inputs)
          .whenCompleteAsync(
              (replies, error) -> {
                if (stopped) return;
                if (error != null
                    || replies == null
                    || replies.size() != group.size()
                    || replies.stream().anyMatch(Optional::isEmpty)) {
                  retry(group, false);
                  return;
                }
                var resolved = replies.stream().map(Optional::orElseThrow).toList();
                if (resolved.stream().anyMatch(r -> r.decision() == Admission.NOT_OWNER)) {
                  retry(group, true);
                } else if (resolved.stream()
                    .anyMatch(r ->
                        !r.decision().settlesSequence() && r.decision() != Admission.REPEATED)) {
                  retry(group, false);
                } else {
                  settled(group, resolved);
                }
              },
              workers);
    } catch (RuntimeException unavailable) {
      retry(group, reroute);
    }
  }

  private void retry(List<Step> group, boolean reroute) {
    long delay;
    synchronized (inputLock) {
      if (stopped) return;
      delay = retryMs;
      retryMs = Math.min(delay * 2, 1000);
    }
    workers.schedule(() -> submit(group, reroute), delay, TimeUnit.MILLISECONDS);
  }

  private void settled(List<Step> group, List<Reply> replies) {
    synchronized (delivery) {
      synchronized (inputLock) {
        if (stopped) return;
        retryMs = 25;
        for (int i = 0; i < group.size(); i++) {
          Step step = unsaved.removeFirst();
          Reply reply = replies.get(i);
          path = CommandTransitions.resumedPath(path, reply.brokenPath());
          // Stored commands answer exclusively via the transactional notice, even when a retry
          // returned a terminal record. A definite pre-admission refusal has no notice.
          String id = step.command().getCommandId();
          if (reply.stored().isEmpty()
              && reply.decision() != Admission.ACCEPT
              && unanswered.containsKey(id)) {
            refusals.put(id, reply.reason());
          }
        }
        changed(group.getFirst().command().getSessionSequence());
      }
      workers.execute(this::nextGroup);
      drainRefusals();
    }
  }

  /** Under delivery, reserve output in typing order, without holding the input lock. */
  private void drainRefusals() {
    while (true) {
      Step step;
      String reason;
      synchronized (inputLock) {
        var first = unanswered.firstEntry();
        if (first == null) return;
        reason = refusals.get(first.getKey());
        if (reason == null) return;
        step = first.getValue();
      }
      if (!served() || !step.reply().write(refusal(reason))) return;
      synchronized (inputLock) {
        String id = step.command().getCommandId();
        refusals.remove(id);
        unanswered.remove(id);
        changed(step.command().getSessionSequence());
      }
    }
  }

  private void changed(long firstSequence) {
    for (Read read : reads) {
      if (firstSequence <= read.target.lastStepSequence()) read.wake();
    }
  }

  /** Serializes the acknowledgment with duplicate deliveries, without blocking typed input. */
  boolean result(Result result) {
    if (result.address().filter(address()::equals).isEmpty()) return false;
    synchronized (delivery) {
      Step step;
      String id = result.commandId();
      synchronized (inputLock) {
        // Output can stop between the connection lookup and this delivery. Retry for proof.
        if (stopped) return false;
        if (result.brokenPath().isPresent()) {
          path = CommandTransitions.resumedPath(path, result.brokenPath().orElseThrow());
        }
        if (id.isEmpty()) {
          if (result.brokenPath().isEmpty()) return false;
          changed(0);
          return true;
        }
        step = unanswered.get(id);
        if (step == null) return true;
        if (result.state() == State.APPLIED) {
          long version = result.appliedVersion().orElseThrow();
          long destination = result.room().orElseThrow();
          if (version < 1 || destination < 1) return false;
          if (version > roomVersion) {
            roomVersion = version;
            room = destination;
            roomRevision++;
            latestAppliedSequence =
                Math.max(latestAppliedSequence, step.command().getSessionSequence());
          }
        } else if (result.state() == State.WAITING || result.state() == State.IN_BATCH)
          return false;
        // The outbox can redeliver an earlier page after a later one. Keep the later
        // result pending until its predecessor has reserved its output position.
        if (unanswered.firstEntry().getValue() != step) return false;
      }
      if (!served()) return false;
      var response =
          result.state() == State.APPLIED
              ? success(
                  PlayerOutput.message(
                      "You move " + step.direction() + ".", "message.gameplay.received"))
              : refusal(result.reason());
      if (result.state() == State.APPLIED && look.postMoveLookEnabled()) {
        if (!step.reply().prepare(() -> withDestination(step, result, response))) return false;
      } else if (!step.reply().write(response)) return false;
      synchronized (inputLock) {
        unanswered.remove(id);
        changed(step.command().getSessionSequence());
      }
      drainRefusals();
      return true;
    }
  }

  // The move has already committed. One bounded snapshot may enrich its answer. Nothing
  // about a missed, corrected or late LOOK can turn it into a refusal or resubmit it.
  private Prepared withDestination(
      Step step, Result result, TextCommandInterpretationResult moved) {
    long destination = result.room().orElseThrow();
    long version = result.appliedVersion().orElseThrow();
    if (!currentRoom(destination, version)) return () -> moved;
    var command = step.command();
    var target =
        lookTarget(command.getExpectedOwner().getRegionEpoch(), command.getSessionSequence(), true);
    var deadline = Deadline.after(1, TimeUnit.SECONDS);
    var read =
        new FutureTask<>(() ->
            look.attempt(
                target,
                destination,
                step.locale(),
                deadline,
                () -> currentRoom(destination, version)));
    try {
      Thread.startVirtualThread(read);
      if (read.get(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS)
              instanceof RegionPlayerLook.View view
          && !deadline.isExpired()
          && view.room() == destination
          && currentRoom(destination, version)) {
        var enriched =
            new TextCommandInterpretationResult(
                moved.commandResult(), List.of(moved.outputs().getFirst(), view.output()));
        return () -> currentRoom(destination, version) ? enriched : moved;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
      // The original move line is still due.
    } finally {
      read.cancel(true);
    }
    return () -> moved;
  }

  private boolean currentRoom(long destination, long version) {
    synchronized (inputLock) {
      if (roomVersion != version || room != destination) return false;
    }
    return served();
  }

  private RegionPlayerLook.Target lookTarget(long epoch, long lastStep, boolean postMove) {
    return new RegionPlayerLook.Target(
        binding.player(),
        address().holder(),
        address().server(),
        UUID.fromString(address().region().getRegionId()),
        epoch,
        lastStep,
        postMove);
  }

  private final class Read implements Runnable {
    private final Answer reply;
    private final String locale;
    private final Deadline deadline = Deadline.after(2, TimeUnit.SECONDS);
    private final RegionPlayerLook.Target target;
    // Reserve two reads apiece for World and Entity in case World corrects the room.
    private int remainingChecks = 6;
    private Thread running;
    private boolean dirty;
    private RegionPlayerLook.View awaitingNotice;
    private long observedRevision;

    Read(Answer reply, String locale, long epoch, long lastStep) {
      this.reply = reply;
      this.locale = locale == null ? "" : locale;
      target = lookTarget(epoch, lastStep, false);
    }

    void expire() {
      synchronized (inputLock) {
        if (!reads.remove(this)) return;
        if (running != null) running.interrupt();
      }
      Thread.startVirtualThread(() -> {
        if (served()) {
          reply.write(failure("STEP_UNDER_WAY", "Your step is still under way."));
        }
      });
    }

    // An inherited step's success is sent only to its original holder. Spread the remaining
    // snapshots across this LOOK's deadline, leaving time for the room read itself.
    private void recheckInherited() {
      if (remainingChecks == 0 || deadline.isExpired()) return;
      int budget = remainingChecks;
      long delay = deadline.timeRemaining(TimeUnit.NANOSECONDS) / (budget + 1);
      workers.schedule(
          () -> {
            synchronized (inputLock) {
              // A save or notice may already have woken this read.
              if (running == null && remainingChecks == budget && reads.contains(this)) wake(true);
            }
          },
          delay,
          TimeUnit.NANOSECONDS);
    }

    void wake() {
      wake(false);
    }

    private void wake(boolean inherited) {
      if (running != null) {
        dirty = true;
        return;
      }
      // A long run of steps can finish on consecutive ticks. Keep the last snapshot for
      // the end of that run. A step typed after LOOK never counts towards this wait.
      // An inherited finish can leave our own step unanswered but paced beyond the next tick.
      if (deadline.isExpired() || remainingChecks == 0) return;
      if (awaitingNotice == null && !inherited && remainingChecks == 1) {
        var first = unanswered.firstEntry();
        if (first != null
            && first.getValue().command().getSessionSequence() <= target.lastStepSequence()) return;
      }
      running = Thread.ofVirtual().unstarted(this);
      running.start();
    }

    @Override
    public void run() {
      long hint;
      synchronized (inputLock) {
        if (!reads.contains(this)) return;
        dirty = false;
        hint = room;
        if (awaitingNotice == null) observedRevision = roomRevision;
      }
      RegionPlayerLook.Outcome result;
      try {
        result =
            awaitingNotice != null
                ? awaitingNotice
                : look.attempt(target, hint, locale, deadline, RegionPlayerCommands.this::served);
      } catch (RuntimeException failure) {
        synchronized (inputLock) {
          if (!reads.remove(this)) return;
        }
        if (served()) {
          reply.write(
              deadline.isExpired()
                  ? failure("STEP_UNDER_WAY", "Your step is still under way.")
                  : failure("LOOK_UNAVAILABLE", "You can't look around right now."));
        }
        return;
      }
      // A newer move must not write between the final room check and the LOOK reply.
      synchronized (delivery) {
        finish(result);
      }
    }

    private boolean current(RegionPlayerLook.View view) {
      // A snapshot can cover delayed predecessor notices, but never a correction
      // by another LOOK or a later step that happens to end in the same room.
      return observedRevision == roomRevision
          || (room == view.room()
              && observedRevision >= lastCorrectionRevision
              && latestAppliedSequence <= view.finishedThrough());
    }

    private void finish(RegionPlayerLook.Outcome result) {
      TextCommandInterpretationResult response;
      synchronized (inputLock) {
        if (!reads.contains(this)) return;
        if (result == RegionPlayerLook.Pending.WAIT
            || result == RegionPlayerLook.Pending.WAIT_INHERITED) {
          remainingChecks--;
          running = null;
          boolean inherited = result == RegionPlayerLook.Pending.WAIT_INHERITED;
          if (dirty) wake(inherited);
          else if (inherited) recheckInherited();
          return;
        }
        // Finish can commit before the notice reaches this socket. Keep the snapshot,
        // waiting only for committed predecessors, never a step waiting for its pace.
        if (result instanceof RegionPlayerLook.View view && !deadline.isExpired()) {
          var first = unanswered.firstEntry();
          if (first != null
              && first.getValue().command().getSessionSequence() <= view.finishedThrough()) {
            awaitingNotice = view;
            running = null;
            return;
          }
        }
        reads.remove(this);
        if (result == RegionPlayerLook.Pending.STOPPED) return;
        if (!deadline.isExpired()
            && result instanceof RegionPlayerLook.View view
            && current(view)) {
          if (room != view.room()) {
            room = view.room();
            roomRevision++;
            lastCorrectionRevision = roomRevision;
          }
          response = success(view.output());
        } else response = failure("STEP_UNDER_WAY", "Your step is still under way.");
      }
      if (served()) reply.write(response);
    }
  }

  private TextCommandInterpretationResult refusal(String reason) {
    return switch (reason) {
      case "NO_PLACE" -> failure("NO_PLACE", "No room for another step. " + pace());
      case "EARLIER_STEP_FAILED" ->
          failure("EARLIER_STEP_FAILED", "You stopped because an earlier step failed.");
      case "EXPIRED_UNKNOWN" ->
          failure("EXPIRED_UNKNOWN", "Your earlier step could not be confirmed.");
      default -> failure("MOVE_NOT_APPLIED", "You can't move that way right now");
    };
  }

  public String pace() {
    long ms = binding.stepDelayMs();
    if (ms == 0) return "You can move once per tick.";
    String seconds = BigDecimal.valueOf(ms, 3).stripTrailingZeros().toPlainString();
    return "You can move one step every " + seconds + (ms == 1000 ? " second." : " seconds.");
  }

  private static TextCommandInterpretationResult success(PlayerOutput output) {
    return new TextCommandInterpretationResult(CommandEnqueueResult.success(), List.of(output));
  }

  private static TextCommandInterpretationResult failure(String code, String message) {
    return new TextCommandInterpretationResult(
        CommandEnqueueResult.failure(code, message),
        List.of(PlayerOutput.error(code, message, "error.gameplay.unavailable", Map.of())));
  }
}
