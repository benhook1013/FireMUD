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
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import net.firedevops.firemud.common.command.BatchTransitions;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.command.MovePlanChecks;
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

  private void settle() {
    var request = SettleRegionRequest.newBuilder().setInstalling(owner);
    if (batch == null || batch.world().isEmpty()) {
      request.setNothingForWorld(Empty.getDefaultInstance());
    } else {
      request.setOpenBatch(batch.world().orElseThrow());
    }
    var message = request.build();
    if (BatchTransitions.settle(Optional.empty(), message, Optional.empty())
        == BatchTransitions.Settle.CONFLICT) {
      stall("invalid settlement");
      return;
    }
    if (!current()) return;
    if (message.hasOpenBatch() && !reserveRetry()) return;
    var result = services.calls.settle(message, callLimit());
    sendAttempt = 0;
    if (result.hasStaleOwner()) {
      retire();
      return;
    }
    if (message.hasOpenBatch()
        && result.hasSettled()
        && MoveBatchContract.answersMatch(message.getOpenBatch(), result.getSettled())) {
      answers = Optional.of(result.getSettled());
    } else if (!message.hasNothingForWorld() || !result.hasInstalledWithoutMoves()) {
      stall("unproven settlement");
      return;
    }
    retry.recovered(now());
    if (batch != null) {
      phase = Phase.FINISH;
      finish(true);
    } else {
      phase = Phase.HOLDERS;
    }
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
          LOG.warn("Region {} lost the reply to a seal", target.region().getRegionId(), failure);
          retire();
        }
      }
      return;
    }
    retry.recovered(now());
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
    if (batch.world().isEmpty()) {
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
    var world = batch.world().orElseThrow();
    var request = ApplyMoveBatchRequest.newBuilder().setBatch(world).build();
    if (!current()) return;
    if (recovering && !reserveRetry()) return;
    var result = services.calls.apply(request, callLimit(), recovering);
    sendAttempt = 0;
    if (result.hasNotOwner()) {
      retire();
      return;
    }
    if (!result.hasStored() || !MoveBatchContract.answersMatch(world, result.getStored())) {
      stall("unproven apply");
      return;
    }
    answers = Optional.of(result.getStored());
    retry.recovered(now());
    phase = Phase.FINISH;
    finish(recovering);
  }

  private void finish(boolean recovering) {
    if (!permitted() || (retry.waiting() && !current())) return;
    var progress = new BatchTransitions.Progress(owner, lastTick, Optional.of(batch.id()));
    if (BatchTransitions.finish(progress, owner, batch, false, answers)
        != BatchTransitions.Finish.COMMIT) {
      stall("invalid finish");
      return;
    }
    if (recovering) services.recovery.finish(owner, batch, answers);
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
    retry.recovered(now());
    isolated = false;
  }

  private void failed(RuntimeException failure) {
    var code = Status.fromThrowable(failure).getCode();
    // A transport error proves nothing about the outcome. Only a definite rejection from
    // the private RPC or invalid returned evidence can fence the region for investigation.
    if ((phase == Phase.PLAN || phase == Phase.APPLY || phase == Phase.SETTLE)
        && switch (code) {
          case INVALID_ARGUMENT, DATA_LOSS, FAILED_PRECONDITION, ALREADY_EXISTS, OUT_OF_RANGE ->
              true;
          default -> false;
        }) {
      stall(phase.name() + " " + code.name());
      return;
    }
    retryAt = retry.failed(now(), phase.name(), failure, sendAttempt);
    sendAttempt = 0;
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
