package net.firedevops.firemud.gamesession.region;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.region.RegionRun.Phase;
import net.firedevops.firemud.gamesession.region.RegionRun.Services;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * One server clock. The monitor protects admission to the pools, never a database or remote call.
 */
public final class RegionScheduler implements SmartLifecycle, AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(RegionScheduler.class);
  private static final int GROUP_SIZE = 128;
  private static final int ITEM_WORKERS = 4;
  private static final int TEARDOWN_WORKERS = 4;
  private static final int FRESH_TEARDOWNS_BEFORE_RETRY = 3;
  private final Services services;
  private final Map<CommandRegion, Slot> regions = new LinkedHashMap<>();
  private final ScheduledExecutorService clock =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("region-clock").factory());
  private final ScheduledExecutorService discovery =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("region-discovery").factory());
  private final Teardowns teardowns = new Teardowns();
  private final ExecutorService endings =
      Executors.newFixedThreadPool(
          TEARDOWN_WORKERS, Thread.ofVirtual().name("region-end-", 0).factory());
  private final ScheduledExecutorService teardown =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("region-teardown").factory());
  private final ScheduledExecutorService delivery =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("region-delivery").factory());
  private final Pool actions;
  private final Pool recovery;
  private final Pool renewals;
  private final Pool items;
  private final Pool selection = new Pool("selection", 2, 1);
  private boolean closed;
  private boolean started;
  private boolean deliveryQueued;
  private boolean discoveryQueued;
  private boolean preferIsolatedSelection;

  public RegionScheduler(
      RegionCommands commands,
      RegionCommands.Recovery recover,
      RegionLeases leases,
      RegionSessions sessions,
      RegionCalls calls,
      RegionSettings settings) {
    this(new Services(commands, recover, leases, sessions, calls, settings, System::nanoTime));
  }

  RegionScheduler(Services services) {
    this.services = services;
    var settings = services.settings();
    actions = new Pool("action", settings.workers(), settings.perWorld());
    recovery =
        new Pool(
            "recovery",
            settings.recoveryWorkers(),
            Math.min(settings.perWorld(), settings.recoveryWorkers() - 1));
    renewals = new Pool("renewal", settings.renewalWorkers(), settings.renewalWorkers() - 1);
    items = new Pool("items", ITEM_WORKERS, Math.min(settings.perWorld(), ITEM_WORKERS - 1));
  }

  // Spring stops high phases first. AuthenticatedDirectTextSessions (MAX_VALUE) closes
  // input and drains admissions before us. The coordination factory stops at phase zero.
  @Override
  public int getPhase() {
    return 1;
  }

  @Override
  public synchronized boolean isRunning() {
    return started && !closed;
  }

  @Override
  public synchronized void start() {
    if (closed || started)
      throw new IllegalStateException("Region clock already started or closed");
    started = true;
    discovery.scheduleWithFixedDelay(this::discover, 0, 1, TimeUnit.SECONDS);
    delivery.scheduleWithFixedDelay(this::deliver, 0, 1, TimeUnit.SECONDS);
    teardown.scheduleWithFixedDelay(this::drain, 0, 1, TimeUnit.SECONDS);
    clock.scheduleWithFixedDelay(this::pulse, 0, 2, TimeUnit.MILLISECONDS);
  }

  /**
   * Coalesce transfer requests on the discovery thread. An in-flight scan may already have
   * snapshotted the roster, so allow one follow-up. Never interrupt a live slot's backoff.
   */
  synchronized void requestDiscovery(CommandRegion region, long epoch) {
    if (!started || closed || discoveryQueued) return;
    var slot = regions.get(region);
    if (slot != null && !slot.run.lost() && slot.run.target.epoch() >= epoch) return;
    discoveryQueued = true;
    discovery.execute(() -> {
      synchronized (RegionScheduler.this) {
        discoveryQueued = false;
      }
      discover();
    });
  }

  /** Backpressure for new moves only. Outstanding commands retain their identities. */
  public synchronized boolean waiting(CommandRegion region) {
    var slot = regions.get(region);
    return slot != null && slot.run.waiting();
  }

  public void sessionEnded(Address address, EndReason reason) {
    services.sessions().stopOutput(address);
    services.recovery().end(address, reason);
    resultsAvailable();
  }

  /** A hint after terminal work. Periodic recovery covers a missed hint or process restart. */
  public synchronized void resultsAvailable() {
    if (!started || closed || deliveryQueued) return;
    deliveryQueued = true;
    delivery.execute(() -> {
      synchronized (RegionScheduler.this) {
        deliveryQueued = false;
      }
      deliver();
    });
  }

  void deliver() {
    try {
      // Hints coalesce. Take one extra page after a full page, skipping unconfirmed notices
      // returned again when the store's cursor wraps around.
      var seen = new HashSet<String>();
      for (int page = 0; page < 2; page++) {
        var pending = services.recovery().pending(GROUP_SIZE);
        var confirmed = new ArrayList<String>();
        for (var notice : pending) {
          if (!seen.add(notice.id())) continue;
          try {
            if (services.sessions().deliver(notice)) confirmed.add(notice.id());
          } catch (RuntimeException unavailable) {
            LOG.warn("Will retry delivery of committed results");
          }
        }
        if (!confirmed.isEmpty()) services.recovery().acknowledgeNotices(List.copyOf(confirmed));
        if (pending.size() < GROUP_SIZE) break;
      }
    } catch (RuntimeException unavailable) {
      LOG.warn("Will retry pending notice lookup or acknowledgement");
    }
  }

  private record TeardownRetry(int seconds, long due) {}

  /** Scan now instead of waiting for the next period. False once this scheduler stops. */
  public synchronized boolean requestTeardowns() {
    if (!isRunning()) return false;
    teardown.execute(this::drain);
    return true;
  }

  void drain() {
    teardowns.beginScan();
    try {
      teardowns.accept(services.recovery().drained());
    } catch (RuntimeException unavailable) {
      teardowns.failed("drained-session lookup");
    }
  }

  boolean draining() {
    synchronized (teardowns) {
      return !teardowns.running.isEmpty();
    }
  }

  /** Only the scan thread reads the backlog. A slow callback cannot delay the next scan. */
  private final class Teardowns {
    private final LinkedHashSet<Address> fresh = new LinkedHashSet<>();
    private final LinkedHashSet<Address> due = new LinkedHashSet<>();
    private final Map<Address, TeardownRetry> retries = new HashMap<>();
    // A false value means another server finished this address. Keep its worker charged
    // until return, but do not resurrect its retry delay on a late local failure.
    private final Map<Address, Boolean> running = new HashMap<>();
    private final HashSet<Address> returned = new HashSet<>();
    private int runningRetries;
    private int freshSinceRetry;
    private boolean scanned;
    private long failures;
    private long lastWarning;

    synchronized void beginScan() {
      scanned = false;
      returned.clear();
    }

    synchronized void accept(List<Address> drained) {
      var outstanding = new HashSet<>(drained);
      running.replaceAll((address, present) -> present && outstanding.contains(address));
      fresh.retainAll(outstanding);
      due.retainAll(outstanding);
      retries.keySet().retainAll(outstanding);
      long now = services.time().getAsLong();
      for (var address : drained) {
        // An acknowledgement can finish after the query snapshot but before we get the rows.
        if (running.containsKey(address) || returned.contains(address)) continue;
        var retry = retries.get(address);
        if (retry == null) fresh.add(address);
        else if (now - retry.due() >= 0) due.add(address);
      }
      scanned = true;
      dispatch();
    }

    // Keep both queues here. New work can overtake queued retries even across scans.
    // While it keeps arriving, due retries still get every fourth start and one worker.
    private void dispatch() {
      if (endings.isShutdown()) return;
      while (running.size() < TEARDOWN_WORKERS && (!fresh.isEmpty() || !due.isEmpty())) {
        boolean retry =
            fresh.isEmpty()
                || (!due.isEmpty()
                    && runningRetries == 0
                    && freshSinceRetry >= FRESH_TEARDOWNS_BEFORE_RETRY);
        var address = (retry ? due : fresh).removeFirst();
        if (retry) runningRetries++;
        freshSinceRetry = retry || due.isEmpty() ? 0 : freshSinceRetry + 1;
        running.put(address, true);
        endings.execute(() -> end(address, retry));
      }
      if (scanned && running.isEmpty() && retries.isEmpty()) recovered();
    }

    private void end(Address address, boolean retry) {
      boolean confirmed = false;
      try {
        services.sessions().teardown(address);
        services.recovery().acknowledgeTeardown(address);
        confirmed = true;
      } catch (RuntimeException unavailable) {
        // Both operations are retried for this exact generation.
      } finally {
        complete(address, retry, confirmed);
      }
    }

    // Release only after both callbacks (including their cleanup) have unwound.
    private synchronized void complete(Address address, boolean retried, boolean confirmed) {
      if (retried) runningRetries--;
      boolean outstanding = Boolean.TRUE.equals(running.remove(address));
      if (!scanned) returned.add(address);
      if (confirmed) {
        retries.remove(address);
      } else if (outstanding) {
        var retry = retries.get(address);
        int seconds = retry == null ? 1 : Math.min(5, retry.seconds() * 2);
        long next = services.time().getAsLong() + TimeUnit.SECONDS.toNanos(seconds);
        retries.put(address, new TeardownRetry(seconds, next));
        failed("session teardown");
      }
      dispatch();
    }

    synchronized void failed(String operation) {
      long now = services.time().getAsLong();
      failures++;
      if (failures == 1) {
        LOG.warn("Will retry {}", operation);
      } else if (now - lastWarning >= TimeUnit.SECONDS.toNanos(30)) {
        LOG.warn("Session teardown still pending (failures={})", failures);
      } else {
        return;
      }
      lastWarning = now;
    }

    synchronized void recovered() {
      if (failures == 0) return;
      LOG.info("Session teardown recovered (failures={})", failures);
      failures = 0;
    }
  }

  private void discover() {
    try {
      reconcile(services.recovery().targets());
    } catch (RuntimeException unavailable) {
      LOG.warn("Will retry region discovery");
    }
  }

  synchronized void reconcile(Collection<Target> targets) {
    if (closed) return;
    var assigned = new HashMap<CommandRegion, Target>();
    for (var target : targets) assigned.put(target.region(), target);
    regions
        .entrySet()
        .removeIf(entry -> {
          var slot = entry.getValue();
          var target = assigned.get(entry.getKey());
          if (target == null
              || slot.run.superseded(target)
              || target.epoch() != slot.run.target.epoch()
              || target.intervalMs() != slot.run.target.intervalMs()) slot.run.retire();
          return slot.run.lost()
              && !slot.busy
              && !slot.renewing
              && (target == null || !slot.run.retryingStall(target));
        });
    var worlds = new java.util.HashSet<World>();
    for (var region : assigned.keySet())
      worlds.add(new World(region.getTenantId(), region.getGameInstanceId()));
    for (var pool : List.of(actions, recovery, renewals, items))
      pool.lastServed.keySet().retainAll(worlds);
    long now = services.time().getAsLong();
    for (var target : targets) {
      try {
        regions.computeIfAbsent(
            target.region(), key -> new Slot(new RegionRun(target, services, now)));
      } catch (IllegalArgumentException | ArithmeticException invalid) {
        LOG.error("Rejected invalid region assignment");
      }
    }
  }

  /** Selection stays active until the worker publishes the next retry or tick deadline. */
  synchronized boolean selecting() {
    return selection.active != 0;
  }

  synchronized void pulse() {
    if (closed) return;
    long now = services.time().getAsLong();
    try {
      var eligible = new ArrayList<Slot>();
      var renew = new ArrayList<Slot>();
      var install = new ArrayList<Slot>();
      for (var slot : regions.values()) {
        if (!slot.renewing && slot.run.renewalDue(now)) renew.add(slot);
        if (!slot.busy
            && !slot.installing
            && !slot.run.lost()
            && slot.run.phase == Phase.DUE
            && slot.run.needsEntity(now)) install.add(slot);
        if (!slot.busy && slot.run.dispatchable() && now - slot.run.retryAt >= 0)
          eligible.add(slot);
      }
      renewals.dispatch(renew, slot -> true, Work.RENEWAL);
      // Longest waiting first, so regions that keep failing cannot starve their own world.
      install.sort(Comparator.comparingLong(slot -> slot.run.entityDue() - now));
      items.dispatch(install, slot -> true, Work.ITEMS);
      eligible.sort(Comparator.comparingLong(slot -> slot.run.due - now));
      recovery.dispatch(
          eligible,
          slot ->
              switch (slot.run.phase) {
                case INSTALL, SETTLE, HOLDERS, APPLY, FINISH, STALL -> true;
                default -> false;
              },
          Work.TICK);
      actions.dispatch(eligible, slot -> slot.run.phase == Phase.PLAN, Work.TICK);
      var due =
          eligible.stream()
              .filter(slot -> !slot.busy && slot.run.phase == Phase.DUE && now - slot.run.due >= 0)
              .toList();
      var group = due.stream().filter(slot -> !slot.run.isolated).limit(GROUP_SIZE).toList();
      // Partition before submitting. A fast group can mark its slots isolated while this
      // pulse is still running. The scheduler must never read a busy slot's tick state.
      var retries =
          IsolatedRetryOrder.oldestFirst(
              due.stream().filter(slot -> slot.run.isolated).toList(),
              slot -> slot.run.retryAt,
              now);
      // Alternate first admission under contention: neither class may always
      // take the last free worker while the other is due. Still fill both slots
      // when possible. Keep grouped due order and admit the longest-waiting isolated retries first.
      boolean groupPending = !group.isEmpty();
      int firstRetry = 0;
      if (groupPending && !retries.isEmpty() && selection.available()) {
        if (preferIsolatedSelection) {
          submit(selection, List.of(retries.getFirst()), Work.SELECTION);
          firstRetry = 1;
        } else {
          submit(selection, group, Work.SELECTION);
          groupPending = false;
        }
        preferIsolatedSelection = !preferIsolatedSelection;
      }
      if (groupPending && selection.available()) submit(selection, group, Work.SELECTION);
      for (int i = firstRetry; i < retries.size() && selection.available(); i++) {
        submit(selection, List.of(retries.get(i)), Work.SELECTION);
      }
    } catch (RuntimeException failure) {
      LOG.error("Failed to schedule region work", failure);
    }
  }

  @Override
  public void stop() {
    close();
  }

  @Override
  public void close() {
    var workers =
        List.<ExecutorService>of(
            clock,
            discovery,
            teardown,
            endings,
            delivery,
            actions.workers,
            recovery.workers,
            renewals.workers,
            items.workers,
            selection.workers);
    boolean drain;
    synchronized (this) {
      if (closed) return;
      closed = true;
      drain = started;
      // Serialize shutdown with the last submission from a returning teardown worker.
      synchronized (teardowns) {
        workers.forEach(ExecutorService::shutdown);
      }
    }
    // The completion callback needs our monitor. Give already admitted work one shared
    // deadline, then leave any sealed, unfinished batch for its successor to settle.
    if (drain) awaitWorkers(workers);
    synchronized (this) {
      regions.values().forEach(slot -> slot.run.retire());
    }
    workers.forEach(ExecutorService::shutdownNow);
    services.leases().releaseAll();
  }

  private static void awaitWorkers(List<ExecutorService> workers) {
    long start = System.nanoTime();
    try {
      for (var worker : workers) {
        long remaining = TimeUnit.SECONDS.toNanos(2) - (System.nanoTime() - start);
        if (remaining <= 0 || !worker.awaitTermination(remaining, TimeUnit.NANOSECONDS)) return;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private record World(String tenant, String instance) {}

  /** Ticks and selection share a slot. Renewals and item installations run beside them. */
  private enum Work {
    TICK,
    SELECTION,
    RENEWAL,
    ITEMS
  }

  // All slot flags and pool accounting are guarded by the scheduler monitor. Submission
  // publishes a slot to its worker. Completion publishes the worker's changes to the clock.
  private static final class Slot {
    final RegionRun run;
    final World world;
    boolean busy;
    boolean renewing;
    boolean installing;

    Slot(RegionRun run) {
      this.run = run;
      var region = run.target.region();
      world = new World(region.getTenantId(), region.getGameInstanceId());
    }

    boolean occupied(Work work) {
      return switch (work) {
        case TICK, SELECTION -> busy;
        case RENEWAL -> renewing;
        case ITEMS -> installing;
      };
    }

    void occupy(Work work, boolean value) {
      switch (work) {
        case TICK, SELECTION -> busy = value;
        case RENEWAL -> renewing = value;
        case ITEMS -> installing = value;
      }
    }
  }

  /** Never queue behind a saturated world. Rotate worlds and take their oldest due region first. */
  private final class Pool {
    private final ExecutorService workers;
    private final int capacity;
    private final int limit;
    private final Map<World, Integer> running = new HashMap<>();
    private final Map<World, Long> lastServed = new HashMap<>();
    private long sequence;
    private int active;

    Pool(String name, int capacity, int limit) {
      this.capacity = capacity;
      this.limit = limit;
      workers =
          Executors.newFixedThreadPool(
              capacity, Thread.ofPlatform().daemon().name("region-" + name + "-", 0).factory());
    }

    boolean available() {
      return active < capacity;
    }

    void dispatch(List<Slot> candidates, Predicate<Slot> accepts, Work work) {
      while (available()) {
        Slot next = null;
        long oldest = Long.MAX_VALUE;
        for (var slot : candidates) {
          if (slot.occupied(work)
              || !accepts.test(slot)
              || running.getOrDefault(slot.world, 0) >= limit) continue;
          long served = lastServed.getOrDefault(slot.world, 0L);
          if (served < oldest) {
            next = slot;
            oldest = served;
          }
        }
        if (next == null) return;
        submit(this, List.of(next), work);
      }
    }
  }

  private synchronized void submit(Pool pool, List<Slot> slots, Work work) {
    var first = slots.getFirst();
    for (var slot : slots) {
      if (slot.occupied(work)) throw new IllegalStateException("Duplicate region dispatch");
    }
    pool.active++;
    if (work != Work.SELECTION) {
      pool.lastServed.put(first.world, ++pool.sequence);
      pool.running.merge(first.world, 1, Integer::sum);
    }
    slots.forEach(slot -> slot.occupy(work, true));
    pool.workers.execute(() -> {
      try {
        switch (work) {
          case TICK -> first.run.run();
          case SELECTION -> RegionRun.select(slots.stream().map(s -> s.run).toList());
          case RENEWAL -> first.run.renew();
          case ITEMS -> first.run.installEntity();
        }
      } catch (RuntimeException failure) {
        slots.forEach(s -> s.run.retire());
        LOG.error("Unexpected region worker failure", failure);
      } finally {
        complete(pool, slots, work);
      }
    });
  }

  private synchronized void complete(Pool pool, List<Slot> slots, Work work) {
    pool.active--;
    if (work != Work.SELECTION)
      pool.running.compute(slots.getFirst().world, (world, count) -> count == 1 ? null : count - 1);
    for (var slot : slots) {
      slot.occupy(work, false);
      if ((work == Work.TICK || work == Work.SELECTION) && slot.run.finished) {
        slot.run.finished = false;
        resultsAvailable();
      }
    }
  }
}
