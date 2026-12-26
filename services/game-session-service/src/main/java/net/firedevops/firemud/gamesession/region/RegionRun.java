package net.firedevops.firemud.gamesession.region;

import com.google.protobuf.Empty;
import io.grpc.Deadline;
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
  private Deadline deadline;
  private boolean takeover;
  private boolean recheckAssignment;
  boolean finished;
  private int failures;
  private String stallReason;
  private final LeaseControl control = new LeaseControl();
  Phase phase = Phase.INSTALL;
  long due;
  long retryAt;
  boolean isolated;

  RegionRun(Target target, Services services, long now) {
    this.target = target;
    this.services = services;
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
        || (target.intervalMs() != services.settings.intervalMs()
            && target.prior().filter(p -> p.getRegionEpoch() == target.epoch()).isEmpty())
        || target
            .prior()
            .filter(p -> !CommandTransitions.installsSuccessor(p, owner, false))
            .isPresent()) {
      throw new IllegalArgumentException("Invalid owner or cadence change inside an epoch");
    }
  }

  private long now() {
    return services.time.getAsLong();
  }

  private Deadline deadline() {
    return Deadline.after(services.settings.callBudgetMs(), TimeUnit.MILLISECONDS);
  }

  /**
   * Publication, activation and withdrawal serialize only local state changes. A late acquisition
   * after shutdown is withdrawn immediately. Network operations never take the monitor.
   */
  private static final class LeaseControl {
    private volatile RegionLeases.Lease lease;
    private volatile boolean lost;
    private volatile long renewAt;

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

  void renew() {
    long start = now();
    try {
      if (!lost() && control.lease.renew()) control.renewAt = nextRenewal(start);
      else retire();
    } catch (RuntimeException unavailable) {
      retire();
    }
  }

  void retire() {
    control.retire();
  }

  boolean lost() {
    return control.lost;
  }

  private boolean current() {
    try {
      if (!lost() && control.lease.current() && !lost()) return true;
    } catch (RuntimeException unavailable) {
      LOG.warn("Could not confirm region lease");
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
    var live = due.stream().filter(RegionRun::current).toList();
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
        else region.failed("eligibility");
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
        region.pick = picked;
        region.deadline = region.deadline();
        region.phase = Phase.PLAN;
      }
    }
  }

  /** Never loop on an error. Only a later dispatch can use a retry slot. */
  void run() {
    if (lost()) return;
    try {
      switch (phase) {
        case INSTALL -> install();
        case SETTLE -> settle();
        case HOLDERS -> holders();
        case PLAN -> plan();
        case APPLY -> apply(deadline(), true);
        case FINISH -> finish(true);
        case STALL -> {
          services.recovery.stall(owner, stallReason);
          retire();
        }
        default -> throw new IllegalStateException("Not dispatchable");
      }
    } catch (RuntimeException failure) {
      failed(phase.name());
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
    var installed = services.recovery.install(target, owner, control.lease.correlation());
    if (!current()) return;
    failures = 0;
    lastTick = installed.lastTick();
    batch = installed.open().orElse(null);
    takeover = true;
    // The store returns the original epoch and interval until an open batch is finished.
    if (batch == null && target.intervalMs() != services.settings.intervalMs()) {
      retire();
      return;
    }
    recheckAssignment = batch != null;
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
    var result = services.calls.settle(message, deadline());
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
    failures = 0;
    if (batch != null) {
      phase = Phase.FINISH;
      finish(true);
    } else {
      phase = Phase.HOLDERS;
    }
  }

  private void holders() {
    if (recheckAssignment) {
      // Closing the batch may reveal a newer epoch. Never admit work under the old owner.
      if (target.intervalMs() != services.settings.intervalMs()
          || services.recovery.targets().stream()
              .noneMatch(t ->
                  t.region().equals(target.region())
                      && t.epoch() == target.epoch()
                      && t.intervalMs() == target.intervalMs()
                      && t.prior().filter(owner::equals).isPresent())) {
        retire();
        return;
      }
      recheckAssignment = false;
    }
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
    if (!ready || !current() || !services.recovery.activate(owner, Map.copyOf(decisions))) {
      retryAt = now() + TimeUnit.MILLISECONDS.toNanos(50);
      return;
    }
    if (!control.activate(owner)) return;
    firstProbe.clear();
    failures = 0;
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
    if (deadline.isExpired()) {
      failed("plan deadline");
      return;
    }
    var planned = services.calls.plan(pick, deadline);
    if (!MovePlanChecks.matches(pick, planned)) {
      stall("plan mismatch");
      return;
    }
    if (deadline.isExpired() || lost()) {
      failed("plan deadline");
      return;
    }
    Optional<Sealed> sealed;
    try {
      sealed = services.commands.seal(pick, planned);
    } catch (RuntimeException ambiguous) {
      // No new pick or new effect IDs until the next owner has inspected the durable seal.
      retire();
      return;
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
    failures = 0;
    if (batch.world().isEmpty()) {
      phase = Phase.FINISH;
      finish(false);
    } else {
      phase = Phase.APPLY;
      if (!deadline.isExpired()) apply(deadline, false);
    }
  }

  private void apply(Deadline limit, boolean recovering) {
    var world = batch.world().orElseThrow();
    var request = ApplyMoveBatchRequest.newBuilder().setBatch(world).build();
    if (!current()) return;
    var result = services.calls.apply(request, limit, recovering);
    if (result.hasNotOwner()) {
      retire();
      return;
    }
    if (!result.hasStored() || !MoveBatchContract.answersMatch(world, result.getStored())) {
      stall("unproven apply");
      return;
    }
    answers = Optional.of(result.getStored());
    failures = 0;
    phase = Phase.FINISH;
    finish(recovering);
  }

  private void finish(boolean recovering) {
    if (lost() || (failures > 0 && !current())) return;
    var progress = new BatchTransitions.Progress(owner, lastTick, Optional.of(batch.id()));
    if (BatchTransitions.finish(progress, owner, batch, false, answers)
        != BatchTransitions.Finish.COMMIT) {
      stall("invalid finish");
      return;
    }
    if (recovering) services.recovery.finish(owner, batch, answers);
    else services.commands.finish(owner, batch, answers);
    // Hint the reader. The committed notice is the only address authority.
    finished = true;
    advance();
  }

  private void advance() {
    lastTick = Math.incrementExact(lastTick);
    due += TimeUnit.MILLISECONDS.toNanos(target.intervalMs());
    phase = takeover ? Phase.HOLDERS : Phase.DUE;
    batch = null;
    pick = null;
    answers = Optional.empty();
    failures = 0;
    isolated = false;
  }

  private void failed(String reason) {
    if (phase == Phase.STALL
        || (phase == Phase.INSTALL
            && (control.lease == null || failures + 1 >= services.settings.attempts()))) {
      retire();
      LOG.error("Region could not install or record stall");
      return;
    }
    if (++failures >= services.settings.attempts()) {
      stall(reason);
      return;
    }
    if (phase == Phase.PLAN) phase = Phase.DUE;
    retryAt = now() + TimeUnit.MILLISECONDS.toNanos(target.intervalMs());
  }

  private void stall(String reason) {
    LOG.error("Region {} stalled during {}", target.region().getRegionId(), reason);
    stallReason = reason;
    phase = Phase.STALL;
  }
}
