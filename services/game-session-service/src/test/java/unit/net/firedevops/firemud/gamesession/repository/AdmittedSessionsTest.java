package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.EndReason;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.Ended;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.Served;
import org.junit.jupiter.api.Test;

final class AdmittedSessionsTest {
  private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");
  private static final long CONTINUITY = NOW.plus(Duration.ofHours(1)).toEpochMilli();

  private final AtomicLong nanos = new AtomicLong();
  private final List<List<OriginalNewLineage>> asked = new ArrayList<>();
  private Function<List<OriginalNewLineage>, LineageCheck> answer =
      lineages -> new LineageCheck(new HashSet<>(lineages), Set.of());
  private final AdmittedSessions sessions =
      new AdmittedSessions(
          lineages -> {
            asked.add(List.copyOf(lineages));
            return answer.apply(lineages);
          },
          Clock.fixed(NOW, ZoneOffset.UTC),
          nanos::get);

  @Test
  void aConfirmedSessionStaysServedWithoutAskingForEachLookup() {
    var player = new Player();
    player.assertServed();
    assertThat(sessions.current(UUID.randomUUID())).isEqualTo(new Ended(EndReason.NOT_SERVED));

    pass(AdmittedSessions.RECHECK_AFTER.minusSeconds(1));
    sessions.recheck();
    assertThat(asked).isEmpty();
    for (int check = 0; check < 5; check++) {
      pass(AdmittedSessions.RECHECK_AFTER);
      sessions.recheck();
    }
    assertThat(asked).hasSize(5);
    player.assertServed();
    assertThat(player.ended.getCount()).isOne();
  }

  @Test
  void aSessionThatAccountEndedIsRefusedAtOnceAndEndsOnce() throws Exception {
    var banned = new Player();
    var other = new Player();
    answer = lineages -> new LineageCheck(Set.of(other.lineage), Set.of(banned.lineage));
    pass(AdmittedSessions.RECHECK_AFTER);
    sessions.recheck();

    assertThat(sessions.current(banned.session)).isEqualTo(new Ended(EndReason.NOT_SERVED));
    other.assertServed();
    assertThat(banned.ended.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(banned.reason).isEqualTo(EndReason.ENDED_BY_ACCOUNT);
    banned.served.close();
    sessions.recheck();
    assertThat(banned.calls).hasValue(1);
    assertThat(other.ended.getCount()).isOne();
  }

  @Test
  void anUnansweredSessionIsAskedAgainAndEndsAtTheLimit() throws Exception {
    var player = new Player();
    answer =
        lineages -> {
          throw new IllegalStateException("Controlled Account outage");
        };
    pass(AdmittedSessions.RECHECK_AFTER);
    sessions.recheck();
    player.assertServed();
    answer = lineages -> new LineageCheck(Set.of(), Set.of());
    sessions.recheck();
    assertThat(asked).hasSize(2);
    player.assertServed();

    // The lookup itself keeps to the limit; it does not wait for the next recheck.
    pass(AdmittedSessions.UNCONFIRMED_LIMIT.minus(AdmittedSessions.RECHECK_AFTER));
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.UNCONFIRMED));
    assertThat(player.calls).hasValue(0);
    sessions.recheck();
    assertThat(asked).hasSize(2);
    assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(player.reason).isEqualTo(EndReason.UNCONFIRMED);
  }

  @Test
  void anOverdueSessionEndsWhileAccountIsStillBeingAsked() throws Exception {
    var player = new Player();
    var asking = new CountDownLatch(1);
    var answered = new CountDownLatch(1);
    answer =
        lineages -> {
          asking.countDown();
          try {
            answered.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
          }
          return new LineageCheck(new HashSet<>(lineages), Set.of());
        };
    try {
      pass(AdmittedSessions.RECHECK_AFTER);
      sessions.start();
      assertThat(asking.await(5, TimeUnit.SECONDS)).isTrue();
      pass(AdmittedSessions.UNCONFIRMED_LIMIT.minus(AdmittedSessions.RECHECK_AFTER));
      sessions.start();
      assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(player.reason).isEqualTo(EndReason.UNCONFIRMED);
    } finally {
      answered.countDown();
    }
    assertThat(asked).hasSize(1);
  }

  @Test
  void aConfirmationCountsFromWhenItWasAsked() {
    var player = new Player();
    answer =
        lineages -> {
          pass(Duration.ofSeconds(10));
          return new LineageCheck(new HashSet<>(lineages), Set.of());
        };
    pass(AdmittedSessions.RECHECK_AFTER);
    sessions.recheck();
    pass(AdmittedSessions.UNCONFIRMED_LIMIT.minusSeconds(10));
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.UNCONFIRMED));
  }

  @Test
  void theDeadlineMovesOnlyWithAConfirmationAndNeverPastTheSessionsOwnTime() {
    var player = new Player();
    var ending = new Player(NOW.plusSeconds(30).toEpochMilli());
    assertThat(until(player)).isEqualTo(NOW.plus(AdmittedSessions.UNCONFIRMED_LIMIT));
    assertThat(until(ending)).isEqualTo(NOW.plusSeconds(30));

    answer = lineages -> new LineageCheck(Set.of(), Set.of());
    pass(AdmittedSessions.RECHECK_AFTER);
    sessions.recheck();
    var left = AdmittedSessions.UNCONFIRMED_LIMIT.minus(AdmittedSessions.RECHECK_AFTER);
    assertThat(until(player)).isEqualTo(NOW.plus(left));

    answer = lineages -> new LineageCheck(new HashSet<>(lineages), Set.of());
    sessions.recheck();
    assertThat(until(player)).isEqualTo(NOW.plus(AdmittedSessions.UNCONFIRMED_LIMIT));
  }

  private Instant until(Player player) {
    return ((Served) sessions.current(player.session)).until();
  }

  @Test
  void manySessionsAreAskedInBatchesAndOneFailureStopsTheRound() {
    for (int player = 0; player < 1_201; player++) new Player();
    pass(AdmittedSessions.RECHECK_AFTER);
    answer =
        lineages -> {
          throw new IllegalStateException("Controlled Account outage");
        };
    sessions.recheck();
    assertThat(asked).hasSize(1);
    asked.clear();
    answer = lineages -> new LineageCheck(new HashSet<>(lineages), Set.of());
    sessions.recheck();
    assertThat(asked).extracting(List::size).containsExactly(500, 500, 201);
  }

  @Test
  void aSessionWhoseTimeIsOverEndsWithoutAskingAccount() throws Exception {
    var player = new Player(NOW.toEpochMilli());
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.CONTINUITY_OVER));
    sessions.recheck();
    assertThat(asked).isEmpty();
    assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(player.reason).isEqualTo(EndReason.CONTINUITY_OVER);
  }

  @Test
  void aClosedSessionIsNeitherServedNorEndedAgain() {
    var player = new Player();
    player.served.close();
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.NOT_SERVED));
    pass(AdmittedSessions.UNCONFIRMED_LIMIT);
    sessions.recheck();
    assertThat(asked).isEmpty();
    assertThat(player.calls).hasValue(0);
  }

  private void pass(Duration time) {
    nanos.addAndGet(time.toNanos());
  }

  private final class Player {
    private final UUID session = UUID.randomUUID();
    private final OriginalNewLineage lineage =
        new OriginalNewLineage(
            UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64), "b".repeat(64), 1, 1);
    private final CountDownLatch ended = new CountDownLatch(1);
    private final AtomicInteger calls = new AtomicInteger();
    private final AdmittedSessions.Binding binding;
    private final AdmittedSessions.Session served;
    private volatile EndReason reason;

    private Player() {
      this(CONTINUITY);
    }

    private Player(long continuityExpiresAtMillis) {
      var identity = mock(CanonicalGameplayBindingIdentity.class);
      when(identity.sessionId()).thenReturn(session.toString());
      binding = new AdmittedSessions.Binding(identity, BigInteger.ONE);
      served =
          sessions.serve(
              binding,
              lineage,
              continuityExpiresAtMillis,
              why -> {
                reason = why;
                calls.incrementAndGet();
                ended.countDown();
              });
    }

    private void assertServed() {
      assertThat(sessions.current(session))
          .isInstanceOfSatisfying(
              Served.class, now -> assertThat(now.binding()).isEqualTo(binding));
    }
  }
}
