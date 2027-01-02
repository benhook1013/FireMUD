package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionalWords.commandName;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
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
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.region.RegionCommands.Source;
import net.firedevops.firemud.gamesession.region.RegionIntake.Input;
import net.firedevops.firemud.gamesession.region.RegionIntake.Reply;
import net.firedevops.firemud.gamesession.text.RegionalText;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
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

  private static final int SPEECH_LINES = 5;
  private static final long SPEECH_INTERVAL_NS = TimeUnit.SECONDS.toNanos(1);
  private static final int MAX_OUTSTANDING = 32;
  private static final int EARLY_LINES = 100;
  private static final int RECENT_SOURCES = 256;
  private static final int SLOW_SECONDS = 3;
  private final Binding binding;
  private final BooleanSupplier served;
  private final BooleanSupplier waiting;
  private long retryMs = 25;
  private final RegionIntake intake;
  private final RegionPlayerLook look;
  private final ScheduledExecutorService workers;
  private final Supplier<RegionOwner> refresh;
  private final Health health;
  private HealthRead readingHealth;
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
  private long latestItemSequence;
  // WEAR can finish before an earlier GET, so the latest sequence doesn't show every change.
  private long itemRevision;
  // EXAMINE can reveal facts used by LOOK, but never changes carried items.
  private long latestFactSequence;
  private long factRevision;
  private boolean saving;
  // A TELL can come from any region of the world, and each counts its own ticks.
  private final Map<String, Source> lastHeard = new HashMap<>();
  // Tells a repeated notice from an older one that arrives late, after a newer one was heard.
  private final Set<Source> recentlyHeard = new LinkedHashSet<>();
  private boolean missed;
  private Answer observer;
  private BooleanSupplier backedUp = () -> false;
  // Null once a write fails, until another confirms the mark. Under awayWrites.
  private Boolean away = Boolean.FALSE;
  private boolean writingAway;
  private final ArrayDeque<AwayMark> awayWrites = new ArrayDeque<>();
  // Lines heard before PLAY has answered. The socket gets them as soon as it can be written.
  private final List<RegionalLine> early = new ArrayList<>();
  // When the speech allowance is full again. Each line moves it on by one interval.
  private long speechFull = System.nanoTime();

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The live socket's writer and its queue check")
  public void observe(Answer socket, BooleanSupplier congested) {
    synchronized (delivery) {
      observer = socket;
      backedUp = congested;
      if (early.isEmpty()) return;
      var lines = early.stream().map(RegionPlayerCommands::heard).toList();
      early.clear();
      // Already acknowledged, so an unwritten line can't come back. Tell the player instead.
      if (!served()
          || !socket.write(
              new TextCommandInterpretationResult(CommandEnqueueResult.success(), lines)))
        missed = true;
    }
  }

  private static PlayerOutput heard(RegionalLine line) {
    return PlayerOutput.notice(RegionalText.render(line));
  }

  /** Called as the socket drains, even when nobody else speaks again. */
  public void outputAvailable() {
    synchronized (delivery) {
      if (missed
          && served()
          && observer != null
          && !backedUp.getAsBoolean()
          && observer.write(success(PlayerOutput.notice(RegionalText.render(kind("MISSED")))))) {
        missed = false;
      }
    }
  }

  private record AwayMark(boolean value, Answer reply) {}

  /** Written in typed order off the input reader, so a slow database never holds up a command. */
  private boolean markAway(boolean value, Answer reply) {
    synchronized (awayWrites) {
      if (reply == null) {
        var last = awayWrites.peekLast();
        if (last == null ? !writingAway && Boolean.FALSE.equals(away) : !last.value()) return true;
      } else if (awayWrites.size() >= MAX_OUTSTANDING) return false;
      awayWrites.addLast(new AwayMark(value, reply));
      if (writingAway) return true;
      writingAway = true;
    }
    Thread.startVirtualThread(this::writeAway);
    return true;
  }

  private void writeAway() {
    while (true) {
      AwayMark mark;
      boolean written;
      synchronized (awayWrites) {
        if (!served()) awayWrites.clear();
        mark = awayWrites.pollFirst();
        if (mark == null) {
          writingAway = false;
          return;
        }
        written = Boolean.valueOf(mark.value()).equals(away);
        // A lost reply can follow a commit. Only a confirmed write restores the cache.
        if (!written) away = null;
      }
      if (!written) {
        try {
          written = look.away(binding.player(), address(), mark.value());
        } catch (RuntimeException unavailable) {
          written = false;
        }
        if (written) {
          synchronized (awayWrites) {
            away = mark.value();
          }
        }
      }
      if (mark.reply() != null && served()) {
        try {
          mark.reply()
              .write(
                  written
                      ? success(
                          PlayerOutput.message(
                              RegionalText.render(kind(mark.value() ? "AFK_ON" : "AFK_OFF"))))
                      : failure("AWAY_UNAVAILABLE", RegionalText.UNAVAILABLE));
        } catch (RuntimeException unavailable) {
          // A reply failure doesn't change the confirmed away mark or stop later marks.
        }
      }
    }
  }

  private static boolean isSpeech(TextCommandType type) {
    return type == TextCommandType.SAY
        || type == TextCommandType.WHISPER
        || type == TextCommandType.TELL;
  }

  private static boolean changesItems(Step step) {
    if (!step.direction().isEmpty()) return false;
    return switch (RegionIntake.decode(step.command().getNormalizedRequest()).getKind()) {
      case KIND_GET, KIND_DROP, KIND_PUT, KIND_TAKE, KIND_WEAR, KIND_REMOVE -> true;
      default -> false;
    };
  }

  private static boolean examines(Step step) {
    return step.direction().isEmpty()
        && RegionIntake.decode(step.command().getNormalizedRequest()).getKind()
            == PlayerAction.Kind.KIND_EXAMINE;
  }

  /** Five lines at once, then one a second. */
  private boolean maySpeak() {
    long now = System.nanoTime();
    long full = speechFull - now < 0 ? now : speechFull;
    if (full - now > (SPEECH_LINES - 1) * SPEECH_INTERVAL_NS) return false;
    speechFull = full + SPEECH_INTERVAL_NS;
    return true;
  }

  private static RegionalLine kind(String kind) {
    return RegionalLine.newBuilder().setKind(kind).build();
  }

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
    this(binding, owner, served, waiting, intake, look, workers, refresh, null);
  }

  @FunctionalInterface
  public interface Health {
    net.firedevops.firemud.entitymanagement.v1.HealthValue read(
        PlayerExecutionContext player, Supplier<RegionOwner> owner, Deadline deadline);
  }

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
      Supplier<RegionOwner> refresh,
      Health health) {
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
    this.health = health;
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
      if (readingHealth != null) {
        readingHealth.running.interrupt();
        readingHealth = null;
      }
    }
  }

  /** The ordinary parser has already canonicalized direction aliases. */
  public boolean receive(TextCommand command, Answer reply) {
    return receive(command, "", reply, () -> {});
  }

  public boolean receive(TextCommand command, String locale, Answer reply, Runnable reportWait) {
    if (!served()) return false;
    if (command.type() == TextCommandType.AFK) {
      if (command.args().size() > 1
          || (!command.args().isEmpty()
              && !"ON".equalsIgnoreCase(command.args().getFirst())
              && !"OFF".equalsIgnoreCase(command.args().getFirst())))
        return immediate(reply, failure("INVALID_ARGUMENT", "Usage: AFK [ON|OFF]"));
      boolean value =
          command.args().isEmpty() || !"OFF".equalsIgnoreCase(command.args().getFirst());
      return markAway(value, reply)
          || immediate(reply, failure("BUSY", "Too many commands waiting. Try again shortly."));
    }
    // A mark that can't be cleared yet never holds up the command. The next one tries again.
    markAway(false, null);
    synchronized (inputLock) {
      if (stopped) return false;
      switch (command.type()) {
        case MOVE, SAY, WHISPER, TELL, GET, DROP, PUT, TAKE, WEAR, REMOVE, EXAMINE -> {
          String direction = "";
          PlayerAction action = null;
          if (command.type() == TextCommandType.MOVE) {
            var payload = command.directionalPayload();
            if (command.args().size() != 1 || payload.isEmpty())
              return immediate(reply, failure("INVALID_ARGUMENT", "Usage: MOVE <direction>"));
            direction = payload.orElseThrow().direction();
          } else {
            try {
              action = RegionalText.parse(command);
            } catch (IllegalArgumentException invalid) {
              return immediate(reply, failure("INVALID_ARGUMENT", invalid.getMessage()));
            }
          }
          if (waiting.getAsBoolean())
            return immediate(
                reply,
                failure(
                    "BUSY",
                    action == null
                        ? "Movement is paused. Try again shortly."
                        : RegionalText.UNAVAILABLE));
          if (unanswered.size() >= MAX_OUTSTANDING || unsaved.size() >= MAX_OUTSTANDING) {
            return immediate(
                reply,
                failure(
                    "BUSY",
                    "Too many "
                        + (action == null ? "steps" : "commands")
                        + " waiting. Try again shortly."));
          }
          if (isSpeech(command.type()) && !maySpeak())
            return immediate(
                reply, failure("BUSY", "You're talking too fast. Wait a moment and try again."));
          // Snapshot both values at typing time. A retry can update only the destination.
          var step =
              step(
                  direction,
                  action,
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
        case STATUS -> {
          if (health == null) return false;
          if (!command.args().isEmpty())
            return immediate(reply, failure("INVALID_ARGUMENT", "Usage: STATUS"));
          if (readingHealth != null)
            return immediate(reply, failure("BUSY", "A status request is already under way."));
          var read = new HealthRead(reply);
          readingHealth = read;
          workers.schedule(
              read::expire,
              read.deadline.timeRemaining(TimeUnit.NANOSECONDS),
              TimeUnit.NANOSECONDS);
          read.running.start();
        }
        case LOOK, INVENTORY -> {
          if (!command.args().isEmpty())
            return immediate(reply, failure("INVALID_ARGUMENT", "Usage: " + command.type().name()));
          if (reads.size() >= MAX_OUTSTANDING)
            return immediate(reply, failure("BUSY", "Too many room requests."));
          var read =
              new Read(
                  reply,
                  locale,
                  owner.getRegionEpoch(),
                  sequence,
                  command.type() == TextCommandType.INVENTORY);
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

  private final class HealthRead implements Runnable {
    private final Answer reply;
    private final Deadline deadline = Deadline.after(2, TimeUnit.SECONDS);
    private final Thread running = Thread.ofVirtual().unstarted(this);

    HealthRead(Answer reply) {
      this.reply = reply;
    }

    private TextCommandInterpretationResult unavailable() {
      return failure("ACTOR_STATE_UNAVAILABLE", "Health is unavailable.");
    }

    void expire() {
      synchronized (inputLock) {
        if (readingHealth != this) return;
        readingHealth = null;
        running.interrupt();
      }
      Thread.startVirtualThread(() -> {
        if (served()) reply.write(unavailable());
      });
    }

    @Override
    public void run() {
      TextCommandInterpretationResult result;
      try {
        result = RegionalHealthOutput.status(health.read(binding.player(), refresh, deadline));
      } catch (RuntimeException unavailable) {
        result = unavailable();
      }
      synchronized (inputLock) {
        if (readingHealth != this) return;
        readingHealth = null;
        if (deadline.isExpired()) result = unavailable();
      }
      if (served()) reply.write(result);
    }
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
      PlayerAction action,
      String locale,
      Answer reply,
      Runnable reportWait,
      RegionOwner destination,
      long typedPath,
      long number) {
    var holder = address().holder();
    var normalized =
        action == null ? RegionIntake.normalize(direction) : RegionIntake.normalize(action);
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
                  step.direction().isEmpty()
                      ? Input.action(
                          step.command().toBuilder().setExpectedOwner(destination).build())
                      : Input.move(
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
      if (!served() || !step.reply().write(refusal(step, reason))) return;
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
  boolean result(Result result, RegionPlayerLook.Arriving view) {
    return results(List.of(result), null, List.of(), view);
  }

  RegionPlayerLook look() {
    return look;
  }

  /** The room these results leave the player in, unless an earlier answer is still missing. */
  Optional<RegionPlayerLook.Arrival> arrival(List<Result> own) {
    if (own.isEmpty() || !look.postMoveLookEnabled() || !served()) return Optional.empty();
    var results = new HashMap<String, Result>();
    for (var result : own) results.put(result.commandId(), result);
    Step moved = null;
    Result arrived = null;
    synchronized (inputLock) {
      for (var typed : unanswered.entrySet()) {
        if (results.isEmpty()) break;
        var result = results.remove(typed.getKey());
        if (result == null) {
          if (refusals.containsKey(typed.getKey())) continue;
          break;
        }
        if (result.state() == State.APPLIED && !typed.getValue().direction().isEmpty()) {
          moved = typed.getValue();
          arrived = result;
        }
      }
      if (arrived == null
          || arrived.room().orElse(0L) < 1
          || arrived.appliedVersion().orElse(0L) < Math.max(1, roomVersion))
        return Optional.empty();
    }
    var command = moved.command();
    return Optional.of(
        new RegionPlayerLook.Arrival(
            lookTarget(
                command.getExpectedOwner().getRegionEpoch(), command.getSessionSequence(), true),
            arrived.room().get(),
            moved.locale()));
  }

  private record Destination(
      long room, long version, int afterLine, RegionPlayerLook.Arriving view) {}

  boolean results(
      List<Result> own, Source source, List<RegionalLine> others, RegionPlayerLook.Arriving view) {
    synchronized (delivery) {
      var output = new ArrayList<PlayerOutput>();
      var answered = new ArrayList<String>();
      var results = new HashMap<String, Result>();
      Destination arrival = null;
      // An answer still waiting for an earlier command. Only the rest of this notice goes ahead.
      boolean held;
      Answer reply = observer;
      CommandEnqueueResult status = CommandEnqueueResult.success();
      synchronized (inputLock) {
        if (stopped) return false;
        for (var result : own) {
          if (result.address().filter(address()::equals).isEmpty()) return false;
          if (result.brokenPath().isPresent())
            path = CommandTransitions.resumedPath(path, result.brokenPath().get());
          var id = result.commandId();
          if (id.isEmpty() && result.brokenPath().isEmpty()) return false;
          var step = unanswered.get(id);
          if (step == null) continue;
          if (result.state() == State.WAITING || result.state() == State.IN_BATCH) return false;
          if (result.state() == State.APPLIED && !step.direction().isEmpty()) {
            long version = result.appliedVersion().orElse(0L);
            long destination = result.room().orElse(0L);
            if (version < 1 || destination < 1) return false;
            if (version > roomVersion) {
              roomVersion = version;
              room = destination;
              roomRevision++;
              latestAppliedSequence =
                  Math.max(latestAppliedSequence, step.command().getSessionSequence());
            }
          }
          if (result.state() == State.APPLIED && changesItems(step)) {
            itemRevision++;
            latestItemSequence = Math.max(latestItemSequence, step.command().getSessionSequence());
          } else if (result.state() == State.APPLIED && examines(step)) {
            factRevision++;
            latestFactSequence = Math.max(latestFactSequence, step.command().getSessionSequence());
          }
          results.put(id, result);
        }
        if (!own.isEmpty() && results.isEmpty()) changed(0);
        // An earlier page may be waiting to retry its write. Process the new location
        // immediately, but offer only a consecutive prefix of the typed commands. A command
        // refused before storage has no result, so its refusal takes its place between them.
        for (var typed : unanswered.entrySet()) {
          if (results.isEmpty()) break;
          var id = typed.getKey();
          var step = typed.getValue();
          var result = results.remove(id);
          var refused = result == null ? refusals.get(id) : null;
          if (result == null && refused == null) break;
          if (result != null && result.state() == State.APPLIED && !step.direction().isEmpty())
            arrival =
                new Destination(
                    result.room().orElseThrow(),
                    result.appliedVersion().orElseThrow(),
                    output.size() + 1,
                    view);
          var response = result == null ? refusal(step, refused) : response(step, result);
          // The status is shown with the first line only. A later refusal has its own line.
          if (answered.isEmpty()) {
            reply = step.reply();
            status = response.commandResult();
          }
          output.addAll(response.outputs());
          answered.add(id);
        }
        held = !results.isEmpty();
      }
      boolean newLines = !others.isEmpty() && source.after(lastHeard.get(source.region()));
      if (!others.isEmpty() && !newLines && !recentlyHeard.contains(source)) {
        // Too late to show in order. Say so once, however often this notice returns.
        missed = true;
        remember(source);
      }
      if (newLines && reply == null) {
        // A later notice may arrive first, so never leave these for a retry.
        lastHeard.put(source.region(), source);
        remember(source);
        newLines = false;
        if (early.size() + others.size() <= EARLY_LINES) early.addAll(others);
        else missed = true;
      }
      boolean slow = backedUp.getAsBoolean();
      if (!slow && missed && reply != null)
        output.add(PlayerOutput.notice(RegionalText.render(kind("MISSED"))));
      if (newLines && !slow) {
        for (var line : others) output.add(heard(line));
      }
      if (!output.isEmpty()) {
        if (reply == null) return false;
        var response = new TextCommandInterpretationResult(status, output);
        var move = arrival;
        if (!served()
            || !(move != null && move.view() != null
                ? reply.prepare(() -> withDestination(move, response))
                : reply.write(response))) return false;
        if (!slow) missed = false;
      }
      if (newLines) {
        lastHeard.put(source.region(), source);
        remember(source);
        if (slow) missed = true;
      }
      if (!answered.isEmpty()) {
        synchronized (inputLock) {
          long first = Long.MAX_VALUE;
          for (var id : answered) {
            var step = unanswered.remove(id);
            refusals.remove(id);
            if (step != null) first = Math.min(first, step.command().getSessionSequence());
          }
          changed(first);
        }
      }
      drainRefusals();
      return !held;
    }
  }

  /** Lines expire after a few seconds, so only recent ones can return. */
  private void remember(Source source) {
    if (recentlyHeard.add(source) && recentlyHeard.size() > RECENT_SOURCES)
      recentlyHeard.remove(recentlyHeard.iterator().next());
  }

  private TextCommandInterpretationResult refusal(Step step, String reason) {
    return step.direction().isEmpty() ? actionRefusal(reason) : refusal(reason);
  }

  private TextCommandInterpretationResult response(Step step, Result result) {
    if (!step.direction().isEmpty()) {
      return result.state() == State.APPLIED
          ? success(
              PlayerOutput.message(
                  "You move " + step.direction() + ".", "message.gameplay.received"))
          : refusal(result.reason());
    }
    var line =
        result
            .line()
            .orElseGet(() -> {
              var action = RegionIntake.decode(step.command().getNormalizedRequest());
              return refused(result.reason()).toBuilder()
                  .setKind(commandName(action.getKind()))
                  .build();
            });
    var text = RegionalText.render(line);
    return result.state() == State.APPLIED
        ? success(PlayerOutput.notice(text))
        : failure(line.getReason(), text);
  }

  // The move has already committed. One bounded snapshot may enrich its answer. Nothing
  // about a missed, corrected or late LOOK can turn it into a refusal or resubmit it.
  // Others wait for the same read, so never cancel it here. It ends by its own deadline.
  private Prepared withDestination(Destination arrival, TextCommandInterpretationResult moved) {
    long destination = arrival.room();
    long version = arrival.version();
    if (!currentRoom(destination, version)) return () -> moved;
    try {
      var deadline = arrival.view().deadline();
      var view =
          arrival
              .view()
              .view()
              .get(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
      if (view.isPresent()
          && !deadline.isExpired()
          && view.get().room() == destination
          && currentRoom(destination, version)) {
        var outputs = new ArrayList<>(moved.outputs());
        outputs.add(arrival.afterLine(), view.get().output());
        var enriched = new TextCommandInterpretationResult(moved.commandResult(), outputs);
        return () -> currentRoom(destination, version) ? enriched : moved;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException | RuntimeException unavailable) {
      // The original move line is still due.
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
    private long observedItemRevision;
    private long observedFactRevision;

    private final boolean inventory;

    Read(Answer reply, String locale, long epoch, long lastStep, boolean inventory) {
      this.inventory = inventory;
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
          reply.write(underWay());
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
        if (awaitingNotice == null) {
          observedRevision = roomRevision;
          observedItemRevision = itemRevision;
          observedFactRevision = factRevision;
        }
      }
      RegionPlayerLook.Outcome result;
      try {
        result =
            awaitingNotice != null
                ? awaitingNotice
                : inventory
                    ? look.inventory(target, hint, deadline, RegionPlayerCommands.this::served)
                    : look.attempt(
                        target, hint, locale, deadline, RegionPlayerCommands.this::served);
      } catch (RuntimeException failure) {
        synchronized (inputLock) {
          if (!reads.remove(this)) return;
        }
        if (served()) {
          reply.write(deadline.isExpired() ? underWay() : unavailable());
        }
        return;
      }
      // A newer move must not write between the final room check and the LOOK reply.
      synchronized (delivery) {
        finish(result);
      }
    }

    private TextCommandInterpretationResult underWay() {
      return failure(
          "STEP_UNDER_WAY",
          inventory ? "Your last command is still under way." : "Your step is still under way.");
    }

    private TextCommandInterpretationResult unavailable() {
      return inventory
          ? failure("INVENTORY_UNAVAILABLE", RegionalText.UNAVAILABLE)
          : failure("LOOK_UNAVAILABLE", "You can't look around right now.");
    }

    private boolean current(RegionPlayerLook.View view) {
      // A later item command of this player changes what they carry and what lies in the room.
      if (observedItemRevision != itemRevision && latestItemSequence > view.finishedThrough())
        return false;
      // What a player carries doesn't depend on the room.
      if (inventory) return true;
      // Newly remembered facts can change visible subjects and LOOK descriptions.
      if (observedFactRevision != factRevision && latestFactSequence > view.finishedThrough())
        return false;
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
          if (!inventory && room != view.room()) {
            room = view.room();
            roomRevision++;
            lastCorrectionRevision = roomRevision;
          }
          response = success(view.output());
        } else response = underWay();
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

  /** Speech and items share the queue with steps, but not their words. */
  private static TextCommandInterpretationResult actionRefusal(String reason) {
    return switch (reason) {
      case "NO_PLACE" -> failure("NO_PLACE", "Too many commands waiting. Try again shortly.");
      case "EARLIER_STEP_FAILED", "EXPIRED_UNKNOWN" ->
          failure(refused(reason).getReason(), RegionalText.render(refused(reason)));
      default -> failure("ACTION_NOT_APPLIED", RegionalText.UNAVAILABLE);
    };
  }

  private static RegionalLine refused(String reason) {
    return kind("REFUSED").toBuilder()
        .setReason("EARLIER_STEP_FAILED".equals(reason) ? "LOST_BEFORE_STAGING" : reason)
        .build();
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
