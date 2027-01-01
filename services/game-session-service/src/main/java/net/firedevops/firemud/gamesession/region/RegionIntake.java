package net.firedevops.firemud.gamesession.region;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.PlayerAction;

/** The connection holder retains one outstanding group per generation until it is settled. */
public final class RegionIntake {
  public enum Kind {
    STEP,
    STEP_BACK,
    PLACE,
    INDEPENDENT
  }

  /** Scheduling metadata is assigned by the authenticated command handler, never by the client. */
  @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Immutable protobuf value")
  public record Input(
      ForwardedCommand command,
      Kind kind,
      String groupKey,
      int priority,
      int cost,
      long dueTick,
      long stepDelayMs) {
    public Input {
      var p = command.getPlayer();
      var owner = command.getExpectedOwner();
      var request = command.getNormalizedRequest();
      if (!request.isEmpty()
          && (!request.isValidUtf8()
              || !request.toStringUtf8().startsWith("v1:")
              || request.toStringUtf8().substring(3).isBlank())) {
        throw new IllegalArgumentException("Unsupported command encoding");
      }
      if (!MoveBatchContract.validOwner(owner)
          || !p.getTenantId().equals(owner.getRegion().getTenantId())
          || !p.getGameInstanceId().equals(owner.getRegion().getGameInstanceId())
          || !CommandSql.uuid(p.getSessionId())
          || !CommandSql.uuid(p.getAccountId())
          || !CommandSql.uuid(p.getCharacterId())
          || !CommandSql.uuid(p.getPlayableStateNamespaceId())
          || !(p.getRealmId().isEmpty() || CommandSql.uuid(p.getRealmId()))
          || !("SHARED".equals(p.getPlayableStateScope())
              || "ISOLATED".equals(p.getPlayableStateScope()))
          || !command.getBindingGeneration().matches("[1-9][0-9]*")
          || command.getFrontEndGeneration() <= 0
          || command.getSessionSequence() <= 0
          || command.getPathNumber() <= 0
          || command.getPathNumber() == Long.MAX_VALUE
          || cost < 1
          || dueTick < 0
          || stepDelayMs < 0
          || kind == null
          || (groupKey != null && groupKey.isBlank())) {
        throw new IllegalArgumentException("Invalid command scope or schedule");
      }
    }

    public static Input move(ForwardedCommand command, long stepDelayMs) {
      return new Input(command, Kind.STEP, null, 0, 1, 0, stepDelayMs);
    }

    public static Input action(ForwardedCommand command) {
      var action = decode(command.getNormalizedRequest());
      var kind =
          switch (action.getKind()) {
            case KIND_WEAR, KIND_REMOVE, KIND_TELL -> Kind.INDEPENDENT;
            default -> Kind.PLACE;
          };
      return new Input(command, kind, null, 0, 1, 0, 0);
    }

    boolean item() {
      var bytes = command.getNormalizedRequest();
      if (!bytes.startsWith(ACTION)) return false;
      return switch (decode(bytes).getKind()) {
        case KIND_SAY, KIND_TELL, KIND_WHISPER -> false;
        default -> true;
      };
    }

    boolean place() {
      return kind != Kind.INDEPENDENT;
    }
  }

  private static final ByteString ACTION = ByteString.copyFromUtf8("v1:action:");

  static ByteString normalize(PlayerAction action) {
    if (!MovePlanChecks.validAction(action) || action.getKind() == PlayerAction.Kind.KIND_CREATE)
      throw new IllegalArgumentException("Invalid player action");
    return ACTION.concat(ByteString.copyFrom(Base64.getEncoder().encode(action.toByteArray())));
  }

  static PlayerAction decode(ByteString bytes) {
    try {
      if (!bytes.startsWith(ACTION)) throw new IllegalArgumentException("Missing player action");
      var action =
          PlayerAction.parseFrom(
              Base64.getDecoder().decode(bytes.substring(ACTION.size()).toByteArray()));
      if (!normalize(action).equals(bytes))
        throw new IllegalArgumentException("Invalid player action");
      return action;
    } catch (InvalidProtocolBufferException invalid) {
      throw new IllegalArgumentException("Invalid player action");
    }
  }

  public static ByteString normalize(String direction) {
    if (direction.isBlank()) throw new IllegalArgumentException("Missing direction");
    return ByteString.copyFromUtf8("v1:" + direction);
  }

  public record Outcome(State state, String reason, Optional<Long> version, long firstTick) {}

  public record Status(Optional<Outcome> stored, String reason) {}

  public record Reply(
      Admission decision, Optional<Outcome> stored, String reason, long brokenPath) {}

  @FunctionalInterface
  public interface Store {
    /** Empty means a skipped region. Retain and retry the complete group, including its IDs. */
    List<Optional<Reply>> save(List<Input> inputs);
  }

  private record Key(
      String tenant, String instance, String session, String generation, long front) {
    static Key of(ForwardedCommand c) {
      var p = c.getPlayer();
      return new Key(
          p.getTenantId(),
          p.getGameInstanceId(),
          p.getSessionId(),
          c.getBindingGeneration(),
          c.getFrontEndGeneration());
    }
  }

  private record Group(List<Input> inputs, CompletableFuture<List<Optional<Reply>>> reply) {}

  private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

  private static final class Rate {
    long start;
    int count;

    Rate(long now) {
      start = now;
    }
  }

  private final Map<Key, Rate> rates = new HashMap<>();
  private final Predicate<ForwardedCommand> served;
  private final Store store;
  private final ScheduledExecutorService executor;
  private final LongSupplier clock;
  private final int limit;
  private final int maxBatch;
  private final long delay;
  private long lastSweep;
  private List<Group> pending = new ArrayList<>();
  private int size;

  public RegionIntake(
      Predicate<ForwardedCommand> served,
      Store store,
      ScheduledExecutorService executor,
      int perSecond) {
    this(served, store, executor, perSecond, 128, Duration.ofMillis(4), System::nanoTime);
  }

  RegionIntake(
      Predicate<ForwardedCommand> served,
      Store store,
      ScheduledExecutorService executor,
      int limit,
      int maxBatch,
      Duration wait,
      LongSupplier clock) {
    if (limit < 1 || maxBatch < 1 || !wait.isPositive())
      throw new IllegalArgumentException("Invalid intake bounds");
    this.served = served;
    this.store = store;
    this.executor = executor;
    this.clock = clock;
    this.limit = limit;
    this.maxBatch = maxBatch;
    this.delay = wait.toNanos();
    this.lastSweep = clock.getAsLong();
  }

  /** A local miss or overload is pre-admission and never advances the durable sequence. */
  public synchronized CompletableFuture<List<Optional<Reply>>> submit(List<Input> commands) {
    var group = List.copyOf(commands);
    if (group.isEmpty() || group.size() > maxBatch)
      throw new IllegalArgumentException("Invalid group size");
    var first = group.getFirst().command();
    var key = Key.of(first);
    long seq = first.getSessionSequence();
    for (var input : group) {
      var c = input.command();
      if (!Key.of(c).equals(key)
          || !c.getExpectedOwner().equals(first.getExpectedOwner())
          || c.getSessionSequence() != seq++)
        throw new IllegalArgumentException("Mixed or non-consecutive group");
      if (!served.test(c))
        return CompletableFuture.failedFuture(new RejectedExecutionException("NOT_SERVED"));
    }
    long now = clock.getAsLong();
    if (now - lastSweep >= SECOND) {
      rates.values().removeIf(rate -> now - rate.start >= SECOND);
      lastSweep = now;
    }
    Rate rate = rates.computeIfAbsent(key, ignored -> new Rate(now));
    if (now - rate.start >= SECOND) {
      rate.start = now;
      rate.count = 0;
    }
    if (group.size() > limit - rate.count)
      return CompletableFuture.failedFuture(new RejectedExecutionException("RATE_LIMIT"));
    rate.count += group.size();
    if (size + group.size() > maxBatch) dispatch(pending);
    var batch = pending;
    var future = new CompletableFuture<List<Optional<Reply>>>();
    future.whenComplete((ignored, error) ->
        io.micrometer.core.instrument.Metrics.timer("gamesession.command.intake")
            .record(Math.max(0, clock.getAsLong() - now), TimeUnit.NANOSECONDS));
    batch.add(new Group(group, future));
    size += group.size();
    if (size == maxBatch) dispatch(batch);
    else if (batch.size() == 1) {
      try {
        executor.schedule(() -> dispatch(batch), delay, TimeUnit.NANOSECONDS);
      } catch (RejectedExecutionException e) {
        pending = new ArrayList<>();
        size = 0;
        future.completeExceptionally(e);
      }
    }
    return future;
  }

  private synchronized void dispatch(List<Group> batch) {
    if (batch != pending) return;
    pending = new ArrayList<>();
    size = 0;
    try {
      executor.execute(() -> save(batch));
    } catch (RejectedExecutionException e) {
      batch.forEach(g -> g.reply().completeExceptionally(e));
    }
  }

  private void save(List<Group> batch) {
    try {
      var valid = new ArrayList<Group>();
      for (var group : batch) {
        if (group.inputs().stream().allMatch(i -> served.test(i.command()))) valid.add(group);
        else group.reply().completeExceptionally(new RejectedExecutionException("NOT_SERVED"));
      }
      if (valid.isEmpty()) return;
      var inputs = valid.stream().flatMap(g -> g.inputs().stream()).toList();
      var replies = List.copyOf(store.save(inputs));
      if (replies.size() != inputs.size())
        throw new IllegalStateException("Incomplete admission reply");
      int offset = 0;
      for (var group : valid) {
        int end = offset + group.inputs().size();
        group.reply().complete(List.copyOf(replies.subList(offset, end)));
        offset = end;
      }
    } catch (RuntimeException e) {
      batch.forEach(g -> g.reply().completeExceptionally(e));
    }
  }
}
