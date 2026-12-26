package net.firedevops.firemud.gamesession.repository;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The admissions this process serves, and how recently Account confirmed each of them.
 *
 * <p>A command looks its session up here, in memory. Account is asked in the background, many
 * sessions in one call. A session that Account ended, or has not confirmed for {@link
 * #UNCONFIRMED_LIMIT}, stops being served and is torn down.
 *
 * <p>Account compares each lineage with the generations it was granted on, which only rise. So a
 * ban that was lifted again before the check still ends the sessions from before it.
 */
public final class AdmittedSessions {
  /**
   * The design allows 60 seconds from a missed authority change to the closed connection. The rest
   * is for the next pass to notice and for closing.
   */
  static final Duration UNCONFIRMED_LIMIT = Duration.ofSeconds(50);

  /** Leaves several more attempts before the limit when a check fails. */
  static final Duration RECHECK_AFTER = Duration.ofSeconds(25);

  private static final Logger LOG = LoggerFactory.getLogger(AdmittedSessions.class);

  private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
  private final AtomicBoolean checking = new AtomicBoolean();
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
        admitted.binding(), admitted.lineage(), admitted.continuityExpiresAtMillis(), onEnded);
  }

  Session serve(
      Binding binding,
      OriginalNewLineage lineage,
      long continuityExpiresAtMillis,
      Consumer<EndReason> onEnded) {
    var session = new Session(binding, lineage, continuityExpiresAtMillis, onEnded);
    if (sessions.putIfAbsent(session.id, session) != null) {
      throw new IllegalStateException("This admission is already served");
    }
    return session;
  }

  /** Whether a session may act now, and under which admission. Asks nobody. */
  public Current current(UUID sessionId) {
    var session = sessions.get(Objects.requireNonNull(sessionId));
    return session == null ? new Ended(EndReason.NOT_SERVED) : session.current();
  }

  /** Beside the shared scheduler, so a slow Account never delays the game tick. */
  @Scheduled(fixedDelayString = "${firemud.game-session.admitted-sessions.recheck-ms:5000}")
  void start() {
    // Not after the checks: a slow Account must not keep an overdue session open.
    endOverdue();
    if (sessions.isEmpty() || !checking.compareAndSet(false, true)) return;
    Thread.ofVirtual()
        .name("admitted-session-recheck")
        .start(() -> {
          try {
            recheck();
          } finally {
            checking.set(false);
          }
        });
  }

  /** Checks the sessions that are due, one batch at a time, and ends those that are over. */
  void recheck() {
    var due = new ArrayList<Session>();
    for (var session : sessions.values()) {
      if (session.current() instanceof Served
          && session.unconfirmedFor() >= RECHECK_AFTER.toNanos()) {
        due.add(session);
      }
    }
    // The longest unconfirmed go first, so a slow Account costs the fewest sessions.
    due.sort((left, right) -> Long.compare(right.unconfirmedFor(), left.unconfirmedFor()));
    int limit = AccountGameplayAdmissionLeaseGrpcCodec.MAX_LINEAGES_PER_CHECK;
    for (int from = 0; from < due.size(); from += limit) {
      if (!check(due.subList(from, Math.min(due.size(), from + limit)))) break;
    }
    endOverdue();
  }

  private void endOverdue() {
    for (var session : sessions.values()) {
      if (session.current() instanceof Ended(var reason)) session.end(reason);
    }
  }

  private boolean check(List<Session> batch) {
    long askedAt = nanos.getAsLong();
    LineageCheck answer;
    try {
      answer = account.apply(batch.stream().map(session -> session.lineage).toList());
    } catch (RuntimeException unavailable) {
      LOG.warn(
          "Account did not answer a session recheck and is asked again sessions={}",
          batch.size(),
          unavailable);
      return false;
    }
    for (var session : batch) {
      if (answer.ended().contains(session.lineage)) {
        session.end(EndReason.ENDED_BY_ACCOUNT);
      } else if (answer.active().contains(session.lineage)) {
        session.confirmedAt = askedAt;
      }
    }
    return true;
  }

  /** One served admission. */
  public final class Session {
    private final UUID id;
    private final Binding binding;
    private final OriginalNewLineage lineage;
    private final long continuityExpiresAtMillis;
    private final Consumer<EndReason> onEnded;
    private final AtomicReference<EndReason> over = new AtomicReference<>();
    private volatile long confirmedAt = nanos.getAsLong();

    private Session(
        Binding binding,
        OriginalNewLineage lineage,
        long continuityExpiresAtMillis,
        Consumer<EndReason> onEnded) {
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
      if (now >= continuityExpiresAtMillis) return new Ended(EndReason.CONTINUITY_OVER);
      long left = UNCONFIRMED_LIMIT.toNanos() - unconfirmedFor();
      if (left <= 0) return new Ended(EndReason.UNCONFIRMED);
      var until = Instant.ofEpochMilli(now).plusNanos(left);
      var continuityEnds = Instant.ofEpochMilli(continuityExpiresAtMillis);
      return new Served(binding, until.isBefore(continuityEnds) ? until : continuityEnds);
    }

    /** The player left; whoever closes the session also ends its durable admission. */
    public void close() {
      over.compareAndSet(null, EndReason.NOT_SERVED);
      sessions.remove(id, this);
    }

    private void end(EndReason reason) {
      if (!over.compareAndSet(null, reason)) return;
      sessions.remove(id, this);
      Thread.ofVirtual().name("admitted-session-ended").start(() -> onEnded.accept(reason));
    }
  }
}
