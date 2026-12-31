package net.firedevops.firemud.gamesession.region;

import com.google.protobuf.Empty;
import io.grpc.Deadline;
import io.grpc.Status;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import net.firedevops.firemud.common.command.BatchTransitions;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.ItemBatchContract;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchRequest;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One serial execution per region. Scheduler admission transfers exclusive tick state to a single
 * worker until completion, including during grouped selection. A renewal or retirement may run
 * concurrently but touches only the lease control and immutable inputs.
 */
final class RegionRun {
  private static final Logger LOG = LoggerFactory.getLogger(RegionRun.class);

  enum Phase {
    INSTALL,
    SETTLE,
    HOLDERS,
    DUE,
    PLAN,
    APPLY,
    FINISH,
    STALL
  }

  record Services(
      RegionCommands commands,
      RegionCommands.Recovery recovery,
      RegionLeases leases,
      RegionSessions sessions,
      RegionCalls calls,
      RegionSettings settings,
      LongSupplier time) {}

  final Target target;
  private final Services services;
  private final RegionOwner owner;
  private final Map<Address, Long> firstProbe = new HashMap<>();
  private long lastTick;
  private PlanMovesRequest pick;
  private Sealed batch;
  private Optional<MoveBatchAnswers> answers = Optional.empty();
  private Optional<ItemBatchAnswers> items = Optional.empty();
  private boolean settledWorld;
  private final EntityReadiness entity;
  private long picked;
  private boolean takeover;
  boolean finished;
  private final RegionBackoff retry;
  private String stallReason;
  private int sendAttempt;
  private final LeaseControl control;
  Phase phase = Phase.INSTALL;
  long due;
  long retryAt;
  boolean isolated;

  RegionRun(Target target, Services services, long now) {
    this.target = target;
    this.services = services;
    retry = new RegionBackoff(target.region(), services.settings.alertAfterAttempts());
    control =
        new LeaseControl(
            new RegionBackoff(target.region(), services.settings.alertAfterAttempts()));
    entity = new EntityReadiness(now);
    due = retryAt = now;
    owner =
        RegionOwner.newBuilder()
            .setRegion(target.region())
            .setRegionEpoch(target.epoch())
            .setExecutorFence(UUID.randomUUID().toString())
            .setOwnerCount(
                target.prior().map(p -> Math.incrementExact(p.getOwnerCount())).orElse(1L))
            .build();
    if (!MoveBatchContract.validOwner(owner)
        || target.intervalMs() < 1
        || (target.intervalMs() != services.settings.intervalMs() && !target.openBatch())
        || (target.openBatch() && target.prior().isEmpty())
        || target
            .prior()
            .filter(p -> !CommandTransitions.installsSuccessor(p, owner, target.openBatch()))
            .isPresent()) {
      throw new IllegalArgumentException("Invalid owner or cadence change inside an epoch");
    }
  }

  private long now() {
    return services.time.getAsLong();
  }

  /**
   * The limit for one call, on every try. An answer slower than the target is still used, because
   * throwing it away only repeats the work while the region falls further behind.
   */
  private static Deadline callLimit() {
    return Deadline.after(2, TimeUnit.SECONDS);
  }

  /**
   * Publication, activation and withdrawal serialize only local state changes. A late acquisition
   * after shutdown is withdrawn immediately. Network operations never take the monitor.
   */
  private static final class LeaseControl {
    private volatile RegionLeases.Lease lease;
    private volatile boolean lost;
    private volatile long renewAt;
    private final RegionBackoff redis;

    LeaseControl(RegionBackoff redis) {
      this.redis = redis;
    }

    synchronized void renewed(long now, long nextRenewal) {
      if (lost) return;
      renewAt = nextRenewal;
      redis.recovered(now);
    }

    synchronized void unconfirmed(long now, RuntimeException failure) {
      if (lost) return;
      if (lease.expired()) retire();
      else renewAt = redis.failed(now, "LEASE", failure);
    }

    synchronized boolean publish(RegionLeases.Lease acquired, long nextRenewal) {
      if (lost) {
        acquired.retire();
        return false;
      }
      renewAt = nextRenewal;
      lease = acquired;
      return true;
    }

    synchronized boolean activate(RegionOwner owner) {
      if (lost) return false;
      lease.activated(owner);
      return true;
    }

    synchronized void retire() {
      if (lost) return;
      lost = true;
      if (lease != null) lease.retire();
    }
  }

  /**
   * Written by both the tick and the independent installation. Kept apart so the tick's own state
   * stays with its single worker.
   */
  private static final class EntityReadiness {
    private RegionItemsServiceSettleRegionRequest settlement;
    private boolean published;
    private long nextAttempt;
    private int failures;

    EntityReadiness(long now) {
      nextAttempt = now;
    }

    synchronized boolean due(long now) {
      return !published && now - nextAttempt >= 0;
    }

    synchronized long nextAttempt() {
      return nextAttempt;
    }

    /**
     * The one request this owner may repeat. Entity refuses a different one from the same owner.
     */
    synchronized RegionItemsServiceSettleRegionRequest settlement(RegionOwner owner) {
      if (settlement == null) {
        settlement =
            RegionItemsServiceSettleRegionRequest.newBuilder()
                .setInstalling(owner)
                .setNothingForEntity(Empty.getDefaultInstance())
                .build();
      }
      return settlement;
    }

    synchronized void settled(RegionItemsServiceSettleRegionRequest request) {
      settlement = request;
    }

    synchronized void ready() {
      published = true;
    }

    synchronized int failed() {
      return ++failures;
    }

    synchronized int recovered() {
      int ended = failures;
      failures = 0;
      return ended;
    }

    synchronized void unavailable(long retryAt) {
      published = false;
      nextAttempt = retryAt;
    }

    synchronized void ended(long retryAt) {
      nextAttempt = retryAt;
    }
  }

  private long nextRenewal(long started) {
    return started + TimeUnit.MILLISECONDS.toNanos(services.settings.leaseMs()) / 3;
  }

  boolean renewalDue(long now) {
    return !lost() && control.lease != null && now - control.renewAt >= 0;
  }

  /**
   * A competing installation can win between discovery and the installation CAS. Once a successor
   * has started closing our region we can never serve it again, even if that successor has died.
   */
  boolean superseded(Target observed) {
    if (target.openBatch() && !observed.openBatch() && target.prior().equals(observed.prior()))
      return true;
    return observed
        .prior()
        .filter(
            p -> p.equals(owner) ? observed.closing() : p.getOwnerCount() >= owner.getOwnerCount())
        .isPresent();
  }

  /** New steps are refused in a real outage or while ticks run late, never for one slow call. */
  boolean waiting() {
    return control.redis.refusing() || retry.refusing();
  }

  /** Local lifetime evidence suffices for a fenced pick or idle transaction. */
  boolean permitted() {
    if (lost()) return false;
    var lease = control.lease;
    if (lease != null && lease.expired()) {
      retire();
      return false;
    }
    return !control.redis.waiting();
  }

  void renew() {
    long start = now();
    if (lost()) return;
    try {
      if (control.lease.expired() || !control.lease.renew()) {
        retire();
        return;
      }
      control.renewed(now(), nextRenewal(start));
    } catch (RuntimeException unavailable) {
      unconfirmed(unavailable);
    }
  }

  void retire() {
    control.retire();
  }

  boolean lost() {
    return control.lost;
  }

  private void unconfirmed(RuntimeException failure) {
    control.unconfirmed(now(), failure);
  }

  private boolean current() {
    if (!permitted()) return false;
    try {
      if (control.lease.current()) return permitted();
    } catch (RuntimeException unavailable) {
      unconfirmed(unavailable);
      return false;
    }
    retire();
    return false;
  }

  CommandTurn turn() {
    return CommandTurn.newBuilder()
        .setOwner(owner)
        .setTickId(Math.incrementExact(lastTick))
        .build();
  }

  /** A single store call for the entire healthy due group, independent of its size. */
  static void select(List<RegionRun> due) {
    var live = due.stream().filter(RegionRun::permitted).toList();
    if (live.isEmpty()) return;
    var services = live.getFirst().services;
    Map<CommandTurn, PlanMovesRequest> picks;
    try {
      picks =
          services.commands.pickOrAdvance(
              live.stream().map(RegionRun::turn).toList(), services.settings.budget());
    } catch (RuntimeException failure) {
      for (var region : live) {
        region.isolated = true;
        if (live.size() > 1) region.retryAt = region.now() + TimeUnit.MILLISECONDS.toNanos(3);
        else region.failed(failure);
      }
      return;
    }
    for (var region : live) {
      var turn = region.turn();
      var picked = picks.get(turn);
      if (picked == null) {
        region.isolated = true;
        region.retryAt = region.now() + TimeUnit.MILLISECONDS.toNanos(3);
      } else if (!turn.equals(picked.getTurn())) {
        region.stall("mismatched pick");
      } else if (picked.getMovesCount() == 0) {
        region.advance();
      } else if (!MovePlanChecks.valid(picked)
          || picked.getMovesCount() > services.settings.actions()) {
        region.stall("invalid pick");
      } else {
        region.retry.recovered(region.now());
        region.pick = picked;
        region.picked = region.now();
        region.phase = Phase.PLAN;
      }
    }
  }

  /** Recording a conflict checks the installed SQL owner, even after the Redis lease is lost. */
  boolean dispatchable() {
    return stallReason != null || permitted();
  }

  boolean retryingStall(Target observed) {
    return stallReason != null && observed.prior().filter(owner::equals).isPresent();
  }

  /** Never loop on an error. Only a later dispatch can use a retry slot. */
  void run() {
    if (!dispatchable()) return;
    try {
      switch (phase) {
        case INSTALL -> install();
        case SETTLE -> settle();
        case HOLDERS -> holders();
        case PLAN -> plan();
        case APPLY -> apply(true);
        case FINISH -> finish(true);
        case STALL -> persistStall();
        default -> throw new IllegalStateException("Not dispatchable");
      }
    } catch (RuntimeException failure) {
      failed(failure);
    }
  }

  private void install() {
    if (control.lease == null) {
      long start = now();
      var grant =
          services.leases.acquire(target.region(), target.epoch(), services.settings.leaseMs());
      if (grant.isEmpty()) {
        retire();
        return;
      }
      if (!control.publish(grant.get(), nextRenewal(start))) return;
    } else if (!current()) {
      return;
    }
    // Repeat the identical fence and correlation if the installation commit reply was lost.
    services.sessions.installing(target, owner);
    var installed = services.recovery.install(target, owner, control.lease.correlation());
    if (!current()) return;
    services.sessions.installed(target, owner);
    retry.recovered(now());
    lastTick = installed.lastTick();
    batch = installed.open().orElse(null);
    takeover = true;
    // The store returns the original epoch and interval until an open batch is finished.
    if (batch == null && target.intervalMs() != services.settings.intervalMs()) {
      retire();
      return;
    }
    if (lastTick < -1
        || (batch != null
            && (!batch.turn().hasTickId()
                || batch.turn().getTickId() != Math.incrementExact(lastTick)
                || !owner.getRegion().equals(batch.turn().getOwner().getRegion())
                || owner.getRegionEpoch() != batch.turn().getOwner().getRegionEpoch()
                || batch.turn().getOwner().getOwnerCount() >= owner.getOwnerCount()))) {
      stall("invalid open batch");
      return;
    }
    phase = Phase.SETTLE;
    settle();
  }

  boolean needsEntity(long time) {
    return entity.due(time);
  }

  long entityDue() {
    return entity.nextAttempt();
  }

  /** Report the first failure and then about once a minute. Never the message of a failure. */
  private void itemsFailed(String reason) {
    Metrics.counter("firemud.regions.items", "event", "not_ready").increment();
    int attempt = entity.failed();
    if (attempt % 60 == 1) {
      LOG.warn(
          "Region {} has no items yet: {} (attempt {})",
          target.region().getRegionId(),
          reason,
          attempt);
    }
  }

  // This job never occupies the tick or lease renewal workers. A stale owner
  // cannot publish readiness, even if the RPC finished immediately before takeover.
  void installEntity() {
    try {
      if (!current()) return;
      // Ask every time. After an outage only an answer shows that Entity is back, and repeating
      // the same settlement changes nothing.
      var request = entity.settlement(owner);
      var reply = services.calls.settleItems(request, callLimit());
      if (reply.hasStaleOwner()) retire();
      boolean settled =
          request.hasOpenBatch()
              ? reply.hasSettled()
                  && ItemBatchContract.answersMatch(request.getOpenBatch(), reply.getSettled())
              : reply.hasInstalledWithoutItems();
      if (!settled) {
        if (!reply.hasStaleOwner()) itemsFailed("answer " + reply.getOutcomeCase());
        return;
      }
      if (!permitted()) return;
      // Mark it first: a tick can use the stored readiness, and withdraw it, before we return.
      entity.ready();
      services.recovery.entityReady(owner);
      int failures = entity.recovered();
      if (failures > 0) {
        LOG.info(
            "Region {} has items after {} failed attempts",
            target.region().getRegionId(),
            failures);
      }
    } catch (RuntimeException unavailable) {
      // Retry independently. Selection keeps blocked items behind their own time gate.
      entity.unavailable(now());
      itemsFailed(
          unavailable.getClass().getSimpleName()
              + " "
              + Status.fromThrowable(unavailable).getCode());
    } finally {
      entity.ended(now() + TimeUnit.SECONDS.toNanos(1));
    }
  }

  private void settle() {
    if (!current()) return;
    boolean owesWorld = !settledWorld && batch != null && batch.world().isPresent();
    boolean owesItems = batch != null && batch.entity().isPresent() && items.isEmpty();
    if ((owesWorld || owesItems) && !reserveRetry()) return;
    dispatch(true, true, !settledWorld, owesItems);
    if (lost() || phase == Phase.STALL) return;
    sendAttempt = 0;
    retry.recovered(now());
    if (batch != null) {
      phase = Phase.FINISH;
      finish(true);
    } else {
      phase = Phase.HOLDERS;
    }
  }

  private void sendWorld(boolean settling, boolean recovering, Deadline limit) {
    if (settling) {
      var request = SettleRegionRequest.newBuilder().setInstalling(owner);
      if (batch == null || batch.world().isEmpty())
        request.setNothingForWorld(Empty.getDefaultInstance());
      else request.setOpenBatch(batch.world().orElseThrow());
      var message = request.build();
      if (BatchTransitions.settle(Optional.empty(), message, Optional.empty())
          == BatchTransitions.Settle.CONFLICT) {
        stall("invalid settlement");
        return;
      }
      var reply = services.calls.settle(message, limit);
      if (reply.hasStaleOwner()) {
        retire();
        return;
      }
      if (message.hasOpenBatch()
          && reply.hasSettled()
          && MoveBatchContract.answersMatch(message.getOpenBatch(), reply.getSettled())) {
        answers = Optional.of(reply.getSettled());
      } else if (!message.hasNothingForWorld() || !reply.hasInstalledWithoutMoves()) {
        stall("unproven settlement");
        return;
      }
      settledWorld = true;
      return;
    }
    var world = batch.world().orElseThrow();
    var reply =
        services.calls.apply(
            ApplyMoveBatchRequest.newBuilder().setBatch(world).build(), limit, recovering);
    if (reply.hasNotOwner()) retire();
    else if (reply.hasStored() && MoveBatchContract.answersMatch(world, reply.getStored()))
      answers = Optional.of(reply.getStored());
    else stall("unproven apply");
  }

  private ItemBatchAnswers sendItems(boolean settling, boolean recovering, Deadline limit) {
    var subset = batch.entity().orElseThrow();
    if (settling) {
      var request =
          RegionItemsServiceSettleRegionRequest.newBuilder()
              .setInstalling(owner)
              .setOpenBatch(subset)
              .build();
      if (BatchTransitions.settle(Optional.empty(), request, Optional.empty())
          != BatchTransitions.Settle.CONFLICT) {
        var reply = services.calls.settleItems(request, limit);
        if (reply.hasStaleOwner()) retire();
        if (reply.hasSettled() && ItemBatchContract.answersMatch(subset, reply.getSettled())) {
          entity.settled(request);
          return reply.getSettled();
        }
      }
    } else {
      var request = ApplyItemBatchRequest.newBuilder().setBatch(subset).build();
      var reply = services.calls.applyItems(request, limit, recovering);
      if (reply.hasNotOwner()) retire();
      if (reply.hasStored() && ItemBatchContract.answersMatch(subset, reply.getStored()))
        return reply.getStored();
    }
    throw Status.DATA_LOSS.asRuntimeException();
  }

  // Join both calls before changing phase, retaining a verified reply even if
  // its peer times out. Each retry consumes one shared reservation.
  private void dispatch(boolean settling, boolean recovering, boolean world, boolean things) {
    var limit = callLimit();
    if (!things) {
      if (world) sendWorld(settling, recovering, limit);
      return;
    }
    var pending = new FutureTask<>(() -> sendItems(settling, recovering, limit));
    if (world) Thread.startVirtualThread(pending);
    else pending.run();
    RuntimeException worldFailure = null;
    try {
      if (world) sendWorld(settling, recovering, limit);
    } catch (RuntimeException failure) {
      worldFailure = failure;
    }
    try {
      items = Optional.of(pending.get());
    } catch (InterruptedException interrupted) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      retire();
    } catch (ExecutionException failure) {
      if (lost() || phase == Phase.STALL) return;
      if (worldFailure != null && contradictory(Status.fromThrowable(worldFailure).getCode()))
        throw worldFailure;
      throw Status.fromThrowable(failure).asRuntimeException();
    }
    if (worldFailure != null) throw worldFailure;
  }

  private boolean stillAssigned() {
    // The old writer may have finished the batch between discovery and installation. Either
    // writer finishing can reveal a new assignment. Check again on each attempt to activate.
    return target.intervalMs() == services.settings.intervalMs()
        && services.recovery.targets().stream()
            .anyMatch(t ->
                t.region().equals(target.region())
                    && t.epoch() == target.epoch()
                    && t.intervalMs() == target.intervalMs()
                    && !t.closing()
                    && !t.openBatch()
                    && t.prior().filter(owner::equals).isPresent());
  }

  private void holders() {
    var decisions = new HashMap<Address, Disposition>();
    var waiting = services.recovery.waiting(owner);
    firstProbe.keySet().retainAll(waiting);
    boolean ready = true;
    for (var address : waiting) {
      long start = firstProbe.computeIfAbsent(address, ignored -> now());
      HolderEvidence evidence;
      try {
        evidence = services.sessions.probe(address);
      } catch (RuntimeException unavailable) {
        evidence = HolderEvidence.NO_REPLY;
      }
      var disposition =
          CommandTransitions.waitingAfterHandoff(
              address.holder(),
              Optional.of(address.holder()),
              evidence,
              Duration.ofNanos(now() - start));
      if (disposition == Disposition.WAIT || disposition == Disposition.ASK_HOLDER) ready = false;
      decisions.put(address, disposition);
    }
    // A pending holder reply must not keep a settled old epoch alive after reassignment.
    if (target.prior().isPresent() && !stillAssigned()) {
      retire();
      return;
    }
    if (!ready || !current() || !services.recovery.activate(owner, Map.copyOf(decisions))) {
      retryAt = now() + TimeUnit.MILLISECONDS.toNanos(50);
      return;
    }
    if (!control.activate(owner)) return;
    firstProbe.clear();
    retry.recovered(now());
    takeover = false;
    phase = Phase.DUE;
    // An immediate first scan does not give each region its own drifting cadence.
    long activated = now();
    long interval = TimeUnit.MILLISECONDS.toNanos(target.intervalMs());
    due += Math.floorDiv(activated - due, interval) * interval;
    retryAt = activated;
  }

  private void plan() {
    if (!current()) return;
    // Reuse the immutable pick. The seal still rechecks revisions and cancellations.
    var planned = services.calls.plan(pick, callLimit());
    if (!MovePlanChecks.matches(pick, planned)) {
      stall("plan mismatch");
      return;
    }
    if (!permitted()) return;
    Optional<Sealed> sealed;
    try {
      sealed = services.commands.seal(pick, planned);
    } catch (RuntimeException failure) {
      switch (CommandSql.sealFailure(failure)) {
        case RETRY -> throw failure;
        case STALL -> stall("SEAL SQLSTATE " + CommandSql.sqlState(failure));
        case UNKNOWN -> {
          // No new pick or new effect IDs until the next owner has inspected the durable seal.
          LOG.warn(
              "Region {} gives up its lease because sealing tick {} failed: {}",
              target.region().getRegionId(),
              turn().getTickId(),
              failure.getClass().getSimpleName());
          retire();
        }
      }
      return;
    }
    retry.recovered(now());
    if (planned.getPlansList().stream()
        .anyMatch(plan -> "ITEM_UNAVAILABLE".equals(plan.getRefusalReason()))) {
      entity.unavailable(now() + TimeUnit.SECONDS.toNanos(1));
    }
    if (sealed.isEmpty()) {
      phase = Phase.DUE;
      retryAt = now() + TimeUnit.MILLISECONDS.toNanos(3);
      return;
    }
    batch = sealed.get();
    var retained = new HashMap<String, PickedMove>();
    for (var plan : batch.plans()) retained.put(plan.getMove().getCommandId(), plan.getMove());
    if (BatchTransitions.seal(pick, planned, turn(), false, retained, sealed)
        != BatchTransitions.Seal.SEAL) {
      stall("invalid seal");
      return;
    }
    if (batch.world().isEmpty() && batch.entity().isEmpty()) {
      phase = Phase.FINISH;
      finish(false);
    } else {
      phase = Phase.APPLY;
      apply(false);
    }
  }

  private boolean reserveRetry() {
    var retryPermit = services.recovery.reserveRetry(owner, batch.id());
    if (retryPermit.stalled()) {
      LOG.error(
          "Region {} stalled with unresolved batch {} after {} reserved sends",
          target.region().getRegionId(),
          batch.id(),
          retryPermit.attempts());
      retire();
      return false;
    }
    if (retryPermit.waitMs() > 0) {
      retryAt = now() + TimeUnit.MILLISECONDS.toNanos(retryPermit.waitMs());
      return false;
    }
    sendAttempt = retryPermit.attempts();
    return permitted();
  }

  private void apply(boolean recovering) {
    if (!current()) return;
    if (recovering && !reserveRetry()) return;
    dispatch(
        false,
        recovering,
        batch.world().isPresent() && answers.isEmpty(),
        batch.entity().isPresent() && items.isEmpty());
    if (lost() || phase == Phase.STALL) return;
    sendAttempt = 0;
    retry.recovered(now());
    phase = Phase.FINISH;
    finish(recovering);
  }

  private void finish(boolean recovering) {
    if (!permitted() || (retry.waiting() && !current())) return;
    var progress = new BatchTransitions.Progress(owner, lastTick, Optional.of(batch.id()));
    if (BatchTransitions.finish(progress, owner, batch, false, answers, items)
        != BatchTransitions.Finish.COMMIT) {
      stall("invalid finish");
      return;
    }
    if (items.isPresent()) {
      if (recovering) services.recovery.finishItems(owner, batch, answers, items.get());
      else services.commands.finishItems(owner, batch, answers, items.get());
    } else if (recovering) services.recovery.finish(owner, batch, answers);
    else services.commands.finish(owner, batch, answers);
    if (pick != null
        && now() - picked > TimeUnit.MILLISECONDS.toNanos(services.settings.targetMs()))
      Metrics.counter("firemud.regions.slow").increment();
    // Hint the reader. The committed notice is the only address authority.
    finished = true;
    advance();
  }

  private void advance() {
    lastTick = Math.incrementExact(lastTick);
    long completed = now();
    long late = completed - due;
    // Refuse steps early, before any database work. A growing queue would make each tick slower.
    if (late > TimeUnit.SECONDS.toNanos(1)) {
      retry.behind(true);
      due = completed;
    } else if (late < TimeUnit.MILLISECONDS.toNanos(target.intervalMs())) {
      retry.behind(false);
    }
    due += TimeUnit.MILLISECONDS.toNanos(target.intervalMs());
    phase = takeover ? Phase.HOLDERS : Phase.DUE;
    batch = null;
    pick = null;
    answers = Optional.empty();
    items = Optional.empty();
    retry.recovered(now());
    isolated = false;
  }

  private void failed(RuntimeException failure) {
    var code = Status.fromThrowable(failure).getCode();
    // A transport error proves nothing about the outcome. Only a definite rejection from
    // the private RPC or invalid returned evidence can fence the region for investigation.
    if ((phase == Phase.PLAN || phase == Phase.APPLY || phase == Phase.SETTLE)
        && contradictory(code)) {
      stall(phase.name() + " " + code.name());
      return;
    }
    retryAt = retry.failed(now(), phase.name(), failure, sendAttempt);
    sendAttempt = 0;
  }

  private static boolean contradictory(Status.Code code) {
    return switch (code) {
      case INVALID_ARGUMENT, DATA_LOSS, FAILED_PRECONDITION, ALREADY_EXISTS, OUT_OF_RANGE -> true;
      default -> false;
    };
  }

  private void stall(String reason) {
    LOG.error("Region {} stalled during {}", target.region().getRegionId(), reason);
    stallReason = reason;
    phase = Phase.STALL;
    persistStall();
  }

  private void persistStall() {
    try {
      services.recovery.stall(owner, stallReason);
    } catch (RuntimeException failure) {
      retryAt = retry.failed(now(), "STALL", failure);
      return;
    }
    stallReason = null;
    retire();
  }
}
