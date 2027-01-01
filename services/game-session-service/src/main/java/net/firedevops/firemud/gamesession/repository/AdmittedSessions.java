package net.firedevops.firemud.gamesession.repository;

import io.grpc.Context;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.format.datetime.standard.DurationFormatterUtils;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The admissions this process serves, and how recently Account confirmed each of them.
 *
 * <p>Background Account rechecks, many sessions in one call, govern local serving and teardown. A
 * session that Account ended, or has not confirmed for {@link #UNCONFIRMED_LIMIT}, stops being
 * served and is torn down. Command authorization does not yet use this in-memory lookup; {@link
 * OrdinaryGameplayAdmissionOwner} still requires the exact active Account lineage on each use.
 *
 * <p>Account compares each lineage with the generations it was granted on, which only rise. So a
 * ban that was lifted again before the check still ends the sessions from before it.
 */
public final class AdmittedSessions implements AutoCloseable {
  /**
   * The design allows 60 seconds from a missed authority change to the closed connection. The rest
   * is for the next pass to notice and for closing.
   */
  static final Duration UNCONFIRMED_LIMIT = Duration.ofSeconds(50);

  /** Leaves several more attempts before the limit when a check fails. */
  static final Duration RECHECK_AFTER = Duration.ofSeconds(25);

  static final String RECHECK_INTERVAL =
      "${firemud.game-session.admitted-sessions.recheck-ms:5000}";

  private static final Logger LOG = LoggerFactory.getLogger(AdmittedSessions.class);

  private static final int BATCH = AccountGameplayAdmissionLeaseGrpcCodec.MAX_LINEAGES_PER_CHECK;
  private static final int CATCH_UP_GROUPS = 10;
  private static final int FRESH_BATCHES_BEFORE_RETRY = 2;
  private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
  private final ScheduledExecutorService checker =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofVirtual().name("admitted-session-recheck").factory());
  private final AtomicBoolean checking = new AtomicBoolean();
  // The index, queues and doubt counters share one lock. Neither commands nor Account calls take
  // it.
  private final AuthorityStreams streams = new AuthorityStreams();
  private final LinkedHashSet<Session> urgent = new LinkedHashSet<>();
  private final LinkedHashSet<Session> catchUp = new LinkedHashSet<>();
  private final LinkedHashSet<Session> routine = new LinkedHashSet<>();
  private final LinkedHashSet<Session> retries = new LinkedHashSet<>();
  private int freshBatchesWhileRetriesWait;
  private final Context.CancellableContext lifetime = Context.ROOT.withCancellation();
  private Thread watcher;
  private boolean waking;
  private ScheduledFuture<?> nextGroup;
  private int groupSize;
  private long groupAt;
  private final Function<List<OriginalNewLineage>, LineageCheck> account;
  private final Clock clock;
  private final LongSupplier nanos;

  AdmittedSessions(Function<List<OriginalNewLineage>, LineageCheck> account, Clock clock) {
    this(account, clock, System::nanoTime);
  }

  AdmittedSessions(
      Function<List<OriginalNewLineage>, LineageCheck> account, Clock clock, LongSupplier nanos) {
    this.account = Objects.requireNonNull(account);
    this.clock = Objects.requireNonNull(clock);
    this.nanos = Objects.requireNonNull(nanos);
  }

  /** What a command needs to know about the admission it runs under. */
  public record Binding(CanonicalGameplayBindingIdentity identity, BigInteger bindingGeneration) {
    public Binding {
      Objects.requireNonNull(identity);
      Objects.requireNonNull(bindingGeneration);
    }
  }

  /** Whether a session may act now. */
  public sealed interface Current permits Served, Ended {}

  /**
   * The session may act until this moment. Only a newer confirmation from Account moves it later.
   */
  public record Served(Binding binding, Instant until) implements Current {}

  public record Ended(EndReason reason) implements Current {}

  public enum EndReason {
    /** Account answered that the admission no longer stands. */
    ENDED_BY_ACCOUNT,
    /** Account did not confirm the admission in time. */
    UNCONFIRMED,
    /** The session's own time is over. */
    CONTINUITY_OVER,
    /** The player left, or this process does not know the session or has already ended it. */
    NOT_SERVED
  }

  /**
   * Serves an admission that Account confirmed just now, until it ends or is closed.
   *
   * @param onEnded told the reason once, on its own thread, when the admission may no longer be
   *     served
   */
  public Session serve(
      OrdinaryGameplayAdmissionOwner.Admitted admitted, Consumer<EndReason> onEnded) {
    return serve(
        admitted.binding(),
        admitted.lineage(),
        admitted.continuityExpiresAtMillis(),
        admitted.confirmedAtNanos(),
        onEnded);
  }

  synchronized Session serve(
      Binding binding,
      OriginalNewLineage lineage,
      long continuityExpiresAtMillis,
      Consumer<EndReason> onEnded) {
    return serve(binding, lineage, continuityExpiresAtMillis, nanos.getAsLong(), onEnded);
  }

  private synchronized Session serve(
      Binding binding,
      OriginalNewLineage lineage,
      long continuityExpiresAtMillis,
      long confirmedAtNanos,
      Consumer<EndReason> onEnded) {
    var session =
        new Session(binding, lineage, continuityExpiresAtMillis, confirmedAtNanos, onEnded);
    if (sessions.putIfAbsent(session.id, session) != null) {
      throw new IllegalStateException("This admission is already served");
    }
    streams.add(binding.identity(), session);
    doubt(session);
    wake();
    return session;
  }

  /** Whether a session may act now, and under which admission. Asks nobody. */
  public Current current(UUID sessionId) {
    var session = sessions.get(Objects.requireNonNull(sessionId));
    return session == null ? new Ended(EndReason.NOT_SERVED) : session.current();
  }

  @FunctionalInterface
  interface Watch {
    void receive(Consumer<WatchAuthorityChangesResponse> receiver);
  }

  synchronized void watch(Watch client) {
    watcher =
        Thread.ofVirtual()
            .name("account-authority-watch")
            .start(() -> lifetime.run(() -> listen(client)));
    wake();
  }

  private void listen(Watch client) {
    long backoffMillis = 250;
    while (!lifetime.isCancelled()) {
      long connectedAt = System.nanoTime();
      var ready = new AtomicBoolean();
      try {
        client.receive(notice -> {
          if (isReadyNotice(notice)) ready.set(true);
          this.notice(notice);
        });
      } catch (RuntimeException unavailable) {
        if (!lifetime.isCancelled()) LOG.warn("Account authority watch interrupted, reconnecting");
      }
      if (lifetime.isCancelled()) return;
      // One check for each established stream interruption. An attempt that
      // did not reach READY does not restart the check for the preceding gap.
      if (!recheckAfterStreamStop(ready.get())) return;
      if (System.nanoTime() - connectedAt > Duration.ofSeconds(30).toNanos()) backoffMillis = 250;
      try {
        Thread.sleep(ThreadLocalRandom.current().nextLong(backoffMillis / 2, backoffMillis));
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
        return;
      }
      backoffMillis = Math.min(30_000, backoffMillis * 2);
    }
  }

  /** A stopped stream starts a fresh check without changing any serving deadlines. */
  synchronized boolean recheckAfterStreamStop(boolean ready) {
    if (lifetime.isCancelled()) return false;
    if (ready) queueCatchUp();
    return true;
  }

  private static boolean isReadyNotice(WatchAuthorityChangesResponse notice) {
    return notice.getKind() == WatchAuthorityChangesResponse.Kind.KIND_READY
        && notice.getOutboxStreamKey().isEmpty()
        && notice.getOutboxSequence().isEmpty();
  }

  synchronized void notice(WatchAuthorityChangesResponse notice) {
    if (lifetime.isCancelled()) return;
    if (isReadyNotice(notice)) {
      queueCatchUp();
      return;
    }
    for (var session : streams.affected(notice, sessions.values())) doubt(session);
    wake();
  }

  private void queueCatchUp() {
    // Invalidate outstanding questions now, even for the last group checked.
    for (var session : sessions.values()) {
      session.doubt++;
      if (!urgent.contains(session) && !retries.contains(session)) catchUp.add(session);
    }
    groupSize = Math.ceilDiv(catchUp.size(), CATCH_UP_GROUPS);
    scheduleGroup(ThreadLocalRandom.current().nextLong(1, 1001));
  }

  private void doubt(Session session) {
    session.doubt++;
    routine.remove(session);
    retries.remove(session);
    catchUp.remove(session);
    urgent.add(session);
  }

  private void scheduleGroup(long delayMillis) {
    groupAt = nanos.getAsLong() + TimeUnit.MILLISECONDS.toNanos(delayMillis);
    if (nextGroup != null) nextGroup.cancel(false);
    if (watcher != null && !catchUp.isEmpty() && !checker.isShutdown()) {
      nextGroup = checker.schedule(this::drain, delayMillis, TimeUnit.MILLISECONDS);
    }
  }

  /** Gather nearby changes in one request. A notice during a call can always schedule another. */
  private void wake() {
    if (watcher == null || urgent.isEmpty() || waking || checker.isShutdown()) return;
    waking = true;
    checker.schedule(
        () -> {
          synchronized (this) {
            waking = false;
          }
          drain();
        },
        5,
        TimeUnit.MILLISECONDS);
  }

  static void requireRecheckInterval(String value) {
    // Use the scheduler's duration grammar, including milliseconds without a unit.
    Duration interval = DurationFormatterUtils.detectAndParse(value);
    if (!interval.isPositive() || interval.compareTo(Duration.ofSeconds(5)) > 0) {
      throw new IllegalArgumentException(
          "firemud.game-session.admitted-sessions.recheck-ms must be positive and at most 5000 ms");
    }
  }

  /** A slow Account must not delay the game tick or the end of an overdue session. */
  @Scheduled(fixedDelayString = RECHECK_INTERVAL, scheduler = "admittedSessionRecheckScheduler")
  synchronized void start() {
    endOverdue();
    if (sessions.isEmpty() || checker.isShutdown() || !checking.compareAndSet(false, true)) return;
    checker.execute(() -> {
      try {
        recheck();
      } finally {
        checking.set(false);
      }
    });
  }

  void recheck() {
    endOverdue();
    synchronized (this) {
      var due = new ArrayList<Session>();
      for (var session : sessions.values()) {
        if (urgent.contains(session)) continue;
        if (session.retry) {
          routine.remove(session);
          catchUp.remove(session);
          retries.add(session);
        } else if (session.unconfirmedFor() >= RECHECK_AFTER.toNanos()) {
          due.add(session);
        }
      }
      long now = nanos.getAsLong();
      due.sort((left, right) -> Long.compare(now - right.confirmedAt, now - left.confirmedAt));
      routine.addAll(due);
    }
    drain();
    endOverdue();
  }

  private void endOverdue() {
    for (var session : sessions.values()) {
      if (session.current() instanceof Ended(var reason)) session.end(reason);
    }
  }

  private record Question(Session session, long doubt) {}

  private record Batch(List<Question> questions, boolean retry) {}

  private synchronized Batch takeBatch(boolean retryAllowed) {
    if (!catchUp.isEmpty() && nanos.getAsLong() - groupAt >= 0) {
      for (int i = 0; i < groupSize && !catchUp.isEmpty(); i++) routine.add(catchUp.removeFirst());
      scheduleGroup(250);
    }
    var batch = new ArrayList<Question>();
    // Allow a bounded number of fresh batches before offering a waiting retry its turn.
    // Keep the two categories separate: one failing lineage must not sink fresh work.
    if (retryAllowed && freshBatchesWhileRetriesWait >= FRESH_BATCHES_BEFORE_RETRY) {
      take(retries, batch);
      if (!batch.isEmpty()) {
        freshBatchesWhileRetriesWait = 0;
        return new Batch(batch, true);
      }
    }
    take(urgent, batch);
    take(routine, batch);
    if (!batch.isEmpty()) {
      freshBatchesWhileRetriesWait =
          retries.isEmpty()
              ? 0
              : Math.min(FRESH_BATCHES_BEFORE_RETRY, freshBatchesWhileRetriesWait + 1);
      return new Batch(batch, false);
    }
    if (retryAllowed) {
      take(retries, batch);
      freshBatchesWhileRetriesWait = 0;
    }
    return new Batch(batch, true);
  }

  private void take(LinkedHashSet<Session> queue, List<Question> batch) {
    while (batch.size() < BATCH && !queue.isEmpty()) {
      var session = queue.removeFirst();
      catchUp.remove(session);
      if (session.current() instanceof Ended(var reason)) {
        session.end(reason);
      } else {
        batch.add(new Question(session, session.doubt));
      }
    }
  }

  /** One caller at a time, reselecting urgent work between batches. */
  private void drain() {
    boolean retryAllowed = true;
    while (!checker.isShutdown()) {
      Batch selected = takeBatch(retryAllowed);
      var batch = selected.questions();
      if (batch.isEmpty()) return;
      var lineages = batch.stream().map(q -> q.session.lineage).toList();
      long askedAt = nanos.getAsLong();
      LineageCheck answer;
      try {
        answer = account.apply(lineages);
      } catch (RuntimeException unavailable) {
        LOG.warn(
            "Account did not answer a session recheck, sessions={}", batch.size(), unavailable);
        synchronized (this) {
          for (var question : batch) question.session.retry = true;
        }
        if (!selected.retry()) return;
        // A failed retry waits for another pass; it must not hold up the remaining fresh work.
        retryAllowed = false;
        continue;
      }
      for (var question : batch) accept(question, answer, askedAt);
    }
  }

  private synchronized void accept(Question question, LineageCheck answer, long askedAt) {
    var session = question.session;
    if (answer.ended().contains(session.lineage)) {
      session.end(EndReason.ENDED_BY_ACCOUNT);
    } else if (session.current() instanceof Ended(var reason)) {
      session.end(reason);
    } else if (question.doubt == session.doubt) {
      session.retry = !answer.active().contains(session.lineage);
      if (!session.retry) session.confirmedAt = askedAt;
    }
  }

  private synchronized void remove(Session session) {
    if (!sessions.remove(session.id, session)) return;
    streams.remove(session.binding.identity(), session);
    urgent.remove(session);
    catchUp.remove(session);
    routine.remove(session);
    retries.remove(session);
  }

  synchronized boolean indexEmpty() {
    return streams.isEmpty()
        && urgent.isEmpty()
        && catchUp.isEmpty()
        && routine.isEmpty()
        && retries.isEmpty();
  }

  @Override
  public synchronized void close() {
    lifetime.cancel(null);
    if (watcher != null) watcher.interrupt();
    checker.shutdownNow();
  }

  /** One served admission. */
  public final class Session {
    private final UUID id;
    private final Binding binding;
    private final OriginalNewLineage lineage;
    private final long continuityExpiresAtMillis;
    private final Consumer<EndReason> onEnded;
    private final AtomicReference<EndReason> over = new AtomicReference<>();
    // A command can observe the wall-clock expiry before a sweep. Keep
    // that terminal observation even if the wall clock later rolls back;
    // the sweep still owns removal and the exactly-once end callback.
    private final AtomicBoolean continuityOver = new AtomicBoolean();
    // Like continuity expiry, an observed confirmation expiry cannot be reversed.
    private final AtomicBoolean unconfirmedOver = new AtomicBoolean();
    private long doubt;
    private boolean retry;
    private volatile long confirmedAt;

    private Session(
        Binding binding,
        OriginalNewLineage lineage,
        long continuityExpiresAtMillis,
        long confirmedAtNanos,
        Consumer<EndReason> onEnded) {
      this.confirmedAt = confirmedAtNanos;
      this.id = UUID.fromString(binding.identity().sessionId());
      this.binding = binding;
      this.lineage = Objects.requireNonNull(lineage);
      this.continuityExpiresAtMillis = continuityExpiresAtMillis;
      this.onEnded = Objects.requireNonNull(onEnded);
    }

    private long unconfirmedFor() {
      return nanos.getAsLong() - confirmedAt;
    }

    private Current current() {
      var reason = over.get();
      if (reason != null) return new Ended(reason);
      long now = clock.millis();
      if (now >= continuityExpiresAtMillis) continuityOver.set(true);
      if (continuityOver.get()) return new Ended(EndReason.CONTINUITY_OVER);
      long left = UNCONFIRMED_LIMIT.toNanos() - unconfirmedFor();
      if (left <= 0) unconfirmedOver.set(true);
      if (unconfirmedOver.get()) return new Ended(EndReason.UNCONFIRMED);
      var until = Instant.ofEpochMilli(now).plusNanos(left);
      var continuityEnds = Instant.ofEpochMilli(continuityExpiresAtMillis);
      return new Served(binding, until.isBefore(continuityEnds) ? until : continuityEnds);
    }

    /**
     * This registration has committed to its end callback, even before the callback runs. An expiry
     * found here commits it at once, so losing the connection before the next sweep cannot turn it
     * into a plain disconnect.
     */
    public boolean endingByCallback() {
      if (current() instanceof Ended(var seen) && seen != EndReason.NOT_SERVED) end(seen);
      var reason = over.get();
      return reason != null && reason != EndReason.NOT_SERVED;
    }

    /**
     * The player left; whoever closes the session also ends its durable admission. An expiry that
     * was already observed keeps its own reason and callback.
     */
    public void close() {
      if (continuityOver.get()) end(EndReason.CONTINUITY_OVER);
      else if (unconfirmedOver.get()) end(EndReason.UNCONFIRMED);
      over.compareAndSet(null, EndReason.NOT_SERVED);
      remove(this);
    }

    private void end(EndReason reason) {
      if (!over.compareAndSet(null, reason)) return;
      remove(this);
      Thread.ofVirtual().name("admitted-session-ended").start(() -> onEnded.accept(reason));
    }
  }
}
