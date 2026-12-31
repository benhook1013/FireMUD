package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.doAnswer;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse.Kind;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.config.FiremudCommandHistoryProperties;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.config.AsyncConfig;
import net.firedevops.firemud.gamesession.config.EffectiveCommandHistorySettingsResolver;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.EndReason;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.Ended;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions.Served;
import net.firedevops.firemud.gamesession.service.PlayerCommandHistoryRetentionSweepJob;
import net.firedevops.firemud.gamesession.service.PlayerCommandHistoryStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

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

  @AfterEach
  void stop() {
    sessions.close();
  }

  private static WatchAuthorityChangesResponse change(String key) {
    return WatchAuthorityChangesResponse.newBuilder()
        .setKind(Kind.KIND_CHANGE)
        .setOutboxStreamKey("account:auth-authority:v1:" + key)
        .setOutboxSequence("1")
        .build();
  }

  @Test
  void noticesSelectOnlyTheirScopeAndNearbyChangesShareOneQuestion() {
    var account = UUID.randomUUID();
    var tenant = UUID.randomUUID();
    var both = new Player(account, tenant, CONTINUITY);
    var sameAccount = new Player(account, UUID.randomUUID(), CONTINUITY);
    var sameTenant = new Player(UUID.randomUUID(), tenant, CONTINUITY);
    var other = new Player();
    var all = List.of(both.lineage, sameAccount.lineage, sameTenant.lineage, other.lineage);
    sessions.recheck();
    assertThat(asked)
        .singleElement()
        .satisfies(batch -> assertThat(batch).containsExactlyInAnyOrderElementsOf(all));
    asked.clear();
    checkScope(change("account/" + account), List.of(both.lineage, sameAccount.lineage));
    checkScope(change("tenant/" + tenant), List.of(both.lineage, sameTenant.lineage));
    checkScope(change("membership/" + account + "/" + tenant), List.of(both.lineage));
    checkScope(change("issuer/" + GameSessionAccountDelegationProfile.ISSUER), all);
    checkScope(change("grant/unknown"), all);
    checkScope(change("membership/" + account), all);
    checkScope(change("account/not-a-uuid"), all);
    checkScope(WatchAuthorityChangesResponse.getDefaultInstance(), all);
    sessions.notice(change("tenant/" + tenant));
    sessions.notice(change("tenant/" + tenant));
    checkScope(
        change("account/" + account),
        List.of(both.lineage, sameAccount.lineage, sameTenant.lineage));
    sessions.notice(change("issuer/" + GameSessionAccountDelegationProfile.ISSUER));
    for (var player : List.of(both, sameAccount, sameTenant, other)) player.served.close();
    assertThat(sessions.indexEmpty()).isTrue();
    sessions.recheck();
    assertThat(asked).isEmpty();
  }

  private void checkScope(WatchAuthorityChangesResponse notice, List<OriginalNewLineage> expected) {
    sessions.notice(notice);
    sessions.recheck();
    assertThat(asked)
        .singleElement()
        .satisfies(batch -> assertThat(batch).containsExactlyInAnyOrderElementsOf(expected));
    asked.clear();
  }

  @Test
  void aPreNoticeConfirmationDoesNotRenewAndTheSecondQuestionIsImmediate() {
    var player = new Player();
    pass(Duration.ofSeconds(10));
    var original = until(player);
    answer =
        lineages -> {
          if (asked.size() == 1) {
            sessions.notice(change("account/" + player.account));
            return new LineageCheck(Set.of(player.lineage), Set.of());
          }
          return new LineageCheck(Set.of(), Set.of());
        };
    sessions.recheck();
    assertThat(asked).containsExactly(List.of(player.lineage), List.of(player.lineage));
    assertThat(until(player)).isEqualTo(original);
    pass(Duration.ofSeconds(40));
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.UNCONFIRMED));
  }

  @Test
  void anEarlierEndedAnswerStillEndsTheSessionAndDropsTheNewQuestion() throws Exception {
    var player = new Player();
    answer =
        lineages -> {
          sessions.notice(change("account/" + player.account));
          return new LineageCheck(Set.of(), Set.of(player.lineage));
        };
    sessions.recheck();
    assertThat(asked).hasSize(1);
    assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(player.reason).isEqualTo(EndReason.ENDED_BY_ACCOUNT);
    assertThat(sessions.indexEmpty()).isTrue();
  }

  @Test
  void readyDoubtsInFlightQuestionsAtOnceAndSpreadsWorkBehindChanges() {
    var target = new Player();
    for (int i = 0; i < 99; i++) new Player();
    var ready = WatchAuthorityChangesResponse.newBuilder().setKind(Kind.KIND_READY).build();
    pass(Duration.ofSeconds(5));
    var original = until(target);
    answer =
        lineages -> {
          sessions.notice(ready);
          return new LineageCheck(new HashSet<>(lineages), Set.of());
        };
    sessions.recheck();
    assertThat(until(target)).isEqualTo(original);
    asked.clear();
    answer = lineages -> new LineageCheck(new HashSet<>(lineages), Set.of());
    checkScope(change("account/" + target.account), List.of(target.lineage));
    pass(Duration.ofSeconds(1));
    for (int group = 0; group < 10; group++) {
      sessions.recheck();
      pass(Duration.ofMillis(250));
    }
    assertThat(asked).hasSize(10);
    assertThat(asked.stream().flatMap(List::stream))
        .hasSize(99)
        .doesNotHaveDuplicates()
        .doesNotContain(target.lineage);
  }

  @Test
  void establishedStreamCompletionGroupsChecksWithoutRestartingOnFailedReconnects() {
    var players = new ArrayList<Player>();
    for (int i = 0; i < 20; i++) players.add(new Player());
    sessions.recheck();
    asked.clear();
    var original = until(players.getFirst());
    assertThat(sessions.recheckAfterStreamStop(false)).isTrue();
    sessions.recheck();
    assertThat(asked).isEmpty();
    assertThat(sessions.recheckAfterStreamStop(true)).isTrue();
    assertThat(until(players.getFirst())).isEqualTo(original);
    pass(Duration.ofSeconds(1));
    sessions.recheck();
    assertThat(asked).hasSize(1);
    assertThat(asked.getFirst()).hasSize(2);
    for (int group = 1; group < 10; group++) {
      assertThat(sessions.recheckAfterStreamStop(false)).isTrue();
      pass(Duration.ofMillis(250));
      sessions.recheck();
    }
    assertThat(asked).hasSize(10).allSatisfy(batch -> assertThat(batch).hasSize(2));
    assertThat(asked.stream().flatMap(List::stream)).hasSize(20).doesNotHaveDuplicates();
  }

  @Test
  void observedConfirmationExpiryRemainsTerminalThroughOrdinarySweep() throws Exception {
    var player = new Player();
    sessions.recheck();
    pass(AdmittedSessions.UNCONFIRMED_LIMIT);
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.UNCONFIRMED));
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.UNCONFIRMED));
    sessions.recheck();
    assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(player.reason).isEqualTo(EndReason.UNCONFIRMED);
    sessions.recheck();
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.NOT_SERVED));
    assertThat(player.calls).hasValue(1);
  }

  @Test
  void anUnansweredNoticePreservesTheOriginalLimit() {
    var player = new Player();
    sessions.recheck();
    pass(Duration.ofSeconds(1));
    sessions.notice(change("account/" + player.account));
    answer =
        lineages -> {
          throw new IllegalStateException("Controlled outage");
        };
    sessions.recheck();
    assertThat(asked).hasSize(2);
    pass(Duration.ofSeconds(48));
    player.assertServed();
    pass(Duration.ofSeconds(1));
    sessions.recheck();
    assertThat(sessions.indexEmpty()).isTrue();
  }

  @Test
  void reconnectDoesNotEndAPlayerAndNoticesWakeTheCheckerWithoutATimerPass() throws Exception {
    var player = new Player();
    var attempts = new AtomicInteger();
    var initial = new CountDownLatch(1);
    var reconnected = new CountDownLatch(1);
    var send = new CountDownLatch(1);
    var stop = new CountDownLatch(1);
    answer =
        lineages -> {
          if (send.getCount() == 0) return new LineageCheck(Set.of(), Set.of(player.lineage));
          initial.countDown();
          return new LineageCheck(Set.of(player.lineage), Set.of());
        };
    sessions.watch(receive -> {
      try {
        if (attempts.incrementAndGet() == 1) {
          initial.await();
          throw new IllegalStateException("Controlled stream loss");
        }
        receive.accept(WatchAuthorityChangesResponse.newBuilder().setKind(Kind.KIND_READY).build());
        reconnected.countDown();
        send.await();
        receive.accept(change("account/" + player.account));
        stop.await();
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      assertThat(reconnected.await(5, TimeUnit.SECONDS)).isTrue();
      player.assertServed();
      send.countDown();
      assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(player.reason).isEqualTo(EndReason.ENDED_BY_ACCOUNT);
      assertThat(attempts.get()).isEqualTo(2);
    } finally {
      sessions.close();
      stop.countDown();
    }
  }

  @Test
  void aConfirmedSessionStaysServedWithoutAskingForEachLookup() {
    var player = new Player();
    player.assertServed();
    sessions.recheck();
    assertThat(asked).containsExactly(List.of(player.lineage));
    asked.clear();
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
    assertThat(banned.served.endingByCallback()).isTrue();
    assertThat(other.served.endingByCallback()).isFalse();
    banned.served.close();
    sessions.recheck();
    assertThat(banned.calls).hasValue(1);
    assertThat(other.ended.getCount()).isOne();
  }

  @Test
  void theCheckIntervalLeavesTimeToCloseTheConnection() {
    AdmittedSessions.requireRecheckInterval("5000");
    AdmittedSessions.requireRecheckInterval("1s");
    for (String interval : List.of("0", "-1", "5001", "PT5.001S", "30s")) {
      assertThatIllegalArgumentException()
          .isThrownBy(() -> AdmittedSessions.requireRecheckInterval(interval))
          .withMessageContaining("recheck-ms");
    }
  }

  @Test
  void omittedAnswersDoNotRenewTheLastConfirmation() throws Exception {
    var player = new Player();
    pass(AdmittedSessions.RECHECK_AFTER);
    sessions.recheck();
    assertThat(until(player)).isEqualTo(NOW.plus(AdmittedSessions.UNCONFIRMED_LIMIT));

    answer = lineages -> new LineageCheck(Set.of(), Set.of());
    pass(AdmittedSessions.RECHECK_AFTER);
    sessions.recheck();
    pass(Duration.ofSeconds(24));
    sessions.recheck();
    assertThat(asked).hasSize(3);
    assertThat(until(player)).isEqualTo(NOW.plusSeconds(1));
    pass(Duration.ofSeconds(1));
    sessions.recheck();
    assertThat(asked).hasSize(3);
    assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(player.reason).isEqualTo(EndReason.UNCONFIRMED);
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
    // The remaining 701 fresh checks finish before the failed 500 are retried.
    assertThat(asked).extracting(List::size).containsExactly(500, 201, 500);
  }

  @Test
  void waitingRetryGetsATurnBetweenSeparateFreshBatches() {
    checkRetryTurn(false);
  }

  @Test
  void failedRetryDoesNotSuspendRemainingFreshBatches() {
    checkRetryTurn(true);
  }

  private void checkRetryTurn(boolean failRetry) {
    var retry = new Player();
    answer =
        lineages -> {
          throw new IllegalStateException("Controlled first check failure");
        };
    sessions.recheck();
    assertThat(asked).containsExactly(List.of(retry.lineage));
    asked.clear();

    var fresh = new ArrayList<Player>();
    for (int i = 0; i < 1_001; i++) fresh.add(new Player());
    answer =
        lineages -> {
          if (failRetry && lineages.contains(retry.lineage)) {
            throw new IllegalStateException("Controlled retry failure");
          }
          return new LineageCheck(new HashSet<>(lineages), Set.of());
        };
    sessions.recheck();

    assertThat(asked).extracting(List::size).containsExactly(500, 500, 1, 1);
    assertThat(asked.get(2)).containsExactly(retry.lineage);
    assertThat(asked.stream().filter(batch -> !batch.contains(retry.lineage)).flatMap(List::stream))
        .containsExactlyInAnyOrderElementsOf(fresh.stream().map(player -> player.lineage).toList());
  }

  @Test
  void repeatedFailureOfOnePeriodicBatchLeavesOtherChecksAndNoticesProgressing() {
    var players = new ArrayList<Player>();
    for (int i = 0; i < 502; i++) players.add(new Player());
    sessions.recheck();
    asked.clear();

    pass(AdmittedSessions.RECHECK_AFTER);
    var failing = new HashSet<OriginalNewLineage>();
    answer =
        lineages -> {
          if (failing.isEmpty()) failing.addAll(lineages);
          if (lineages.stream().anyMatch(failing::contains)) {
            throw new IllegalStateException("Controlled batch failure");
          }
          return new LineageCheck(new HashSet<>(lineages), Set.of());
        };
    sessions.recheck();
    assertThat(asked).hasSize(1);
    assertThat(failing).hasSize(500);
    var untouched = players.stream().filter(player -> !failing.contains(player.lineage)).toList();
    var failed =
        players.stream()
            .filter(player -> failing.contains(player.lineage))
            .findFirst()
            .orElseThrow();

    pass(Duration.ofSeconds(5));
    sessions.recheck();
    assertThat(asked).extracting(List::size).containsExactly(500, 2, 500);
    assertThat(asked.get(1))
        .containsExactlyInAnyOrder(untouched.getFirst().lineage, untouched.getLast().lineage);
    assertThat(asked.get(2)).containsExactlyInAnyOrderElementsOf(failing);

    // A fresh notice about a failed session still takes priority over the retry queue.
    sessions.notice(change("account/" + failed.account));
    sessions.recheck();
    assertThat(asked).hasSize(4);
    assertThat(asked.getLast()).containsExactly(failed.lineage);

    pass(Duration.ofSeconds(20));
    assertThat(sessions.current(failed.session)).isEqualTo(new Ended(EndReason.UNCONFIRMED));
    for (var player : untouched) player.assertServed();
  }

  @Test
  void delayedHandoffRetainsTheOriginalConfirmationStart() throws Exception {
    var account = UUID.randomUUID();
    var tenant = UUID.randomUUID();
    var session = UUID.randomUUID();
    var identity = mock(CanonicalGameplayBindingIdentity.class);
    when(identity.accountId()).thenReturn(account);
    when(identity.tenantId()).thenReturn(tenant);
    when(identity.issuerId()).thenReturn(GameSessionAccountDelegationProfile.ISSUER);
    when(identity.sessionId()).thenReturn(session.toString());
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    when(admitted.binding()).thenReturn(new AdmittedSessions.Binding(identity, BigInteger.ONE));
    when(admitted.lineage())
        .thenReturn(
            new OriginalNewLineage(
                UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64), "b".repeat(64), 1, 1));
    when(admitted.continuityExpiresAtMillis()).thenReturn(CONTINUITY);
    when(admitted.confirmedAtNanos()).thenReturn(nanos.get());
    pass(Duration.ofSeconds(49));
    var ended = new CountDownLatch(1);
    sessions.serve(admitted, why -> ended.countDown());
    assertThat(sessions.current(session))
        .isInstanceOfSatisfying(
            Served.class, now -> assertThat(now.until()).isEqualTo(NOW.plusSeconds(1)));
    pass(Duration.ofSeconds(1));
    assertThat(sessions.current(session)).isEqualTo(new Ended(EndReason.UNCONFIRMED));
    sessions.recheck();
    assertThat(asked).isEmpty();
    assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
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
  void observedContinuityExpirySurvivesClockRollbackAndEndsExactlyOnce() throws Exception {
    var wall = new AtomicLong(NOW.toEpochMilli());
    var clock = mock(Clock.class);
    when(clock.millis()).thenAnswer(ignored -> wall.get());
    var accountCalls = new AtomicInteger();
    try (var registry =
        new AdmittedSessions(
            lineages -> {
              accountCalls.incrementAndGet();
              return new LineageCheck(new HashSet<>(lineages), Set.of());
            },
            clock,
            nanos::get)) {
      var session = UUID.randomUUID();
      var identity = mock(CanonicalGameplayBindingIdentity.class);
      when(identity.accountId()).thenReturn(UUID.randomUUID());
      when(identity.tenantId()).thenReturn(UUID.randomUUID());
      when(identity.issuerId()).thenReturn(GameSessionAccountDelegationProfile.ISSUER);
      when(identity.sessionId()).thenReturn(session.toString());
      var binding = new AdmittedSessions.Binding(identity, BigInteger.ONE);
      var lineage =
          new OriginalNewLineage(
              UUID.randomUUID(), UUID.randomUUID(), 1, "a".repeat(64), "b".repeat(64), 1, 1);
      var reasons = new ConcurrentLinkedQueue<EndReason>();
      var ended = new CountDownLatch(1);
      var served =
          registry.serve(
              binding,
              lineage,
              CONTINUITY,
              reason -> {
                reasons.add(reason);
                ended.countDown();
              });

      assertThat(registry.current(session)).isInstanceOf(Served.class);
      wall.set(CONTINUITY);
      assertThat(registry.current(session)).isEqualTo(new Ended(EndReason.CONTINUITY_OVER));
      // The wall clock rolls back before the periodic sweep; monotonic
      // confirmation time has not advanced at all.
      wall.set(NOW.toEpochMilli());
      assertThat(registry.current(session)).isEqualTo(new Ended(EndReason.CONTINUITY_OVER));
      assertThat(reasons).isEmpty();

      registry.recheck();
      assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(registry.current(session)).isEqualTo(new Ended(EndReason.NOT_SERVED));
      assertThat(registry.indexEmpty()).isTrue();
      assertThat(accountCalls).hasValue(0);
      served.close();
      registry.recheck();
      assertThat(reasons).containsExactly(EndReason.CONTINUITY_OVER);
    }
  }

  @ParameterizedTest
  @CsvSource({"true,true", "true,false", "false,true", "false,false"})
  void anExpirySeenBeforeTheSweepIsNotLostToADisconnect(boolean unconfirmed, boolean asked)
      throws Exception {
    var player = new Player(unconfirmed ? CONTINUITY : NOW.toEpochMilli());
    if (unconfirmed) pass(AdmittedSessions.UNCONFIRMED_LIMIT);
    var expected = unconfirmed ? EndReason.UNCONFIRMED : EndReason.CONTINUITY_OVER;
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(expected));
    if (asked) assertThat(player.served.endingByCallback()).isTrue();

    player.served.close();

    assertThat(player.ended.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(player.reason).isEqualTo(expected);
    sessions.recheck();
    assertThat(player.calls).hasValue(1);
    assertThat(sessions.indexEmpty()).isTrue();
  }

  @Test
  void aClosedSessionIsNeitherServedNorEndedAgain() {
    var player = new Player();
    player.served.close();
    assertThat(player.served.endingByCallback()).isFalse();
    assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.NOT_SERVED));
    pass(AdmittedSessions.UNCONFIRMED_LIMIT);
    sessions.recheck();
    assertThat(asked).isEmpty();
    assertThat(player.calls).hasValue(0);
  }

  @Test
  void periodicAdmissionExpiryRunsWhileTranscriptRetentionIsBlocked() throws Exception {
    var retentionEntered = new CountDownLatch(1);
    var releaseRetention = new CountDownLatch(1);
    var repository = mock(PlayerCommandHistoryRepository.class);
    var storage = mock(PlayerCommandHistoryStorageService.class);
    var settings = mock(EffectiveCommandHistorySettingsResolver.class);
    var scope = new PlayerCommandHistoryRepository.HistoryScope(1, 2, 3);
    when(repository.tryLockRetentionSweep()).thenReturn(true);
    when(repository.retentionSweepState())
        .thenReturn(new PlayerCommandHistoryRepository.RetentionSweepState(null, 0));
    when(repository.findDistinctScopesAfter(null, 500)).thenReturn(List.of(scope));
    when(settings.commandHistory(1, 2)).thenReturn(new FiremudCommandHistoryProperties(10));
    doAnswer(
            invocation -> {
              retentionEntered.countDown();
              if (!releaseRetention.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Controlled transcript purge never released");
              }
              return null;
            })
        .when(storage)
        .trimToMaxEntries(1, 2, 3, 10);

    ThreadPoolTaskScheduler admissionTrigger;
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "scheduler-test",
                  Map.of(
                      "firemud.game-session.admitted-sessions.recheck-ms", "10",
                      "firemud.command-history.retention-sweep-ms", "60000")));
      context.register(AsyncConfig.class, ScheduledMethods.class);
      context.registerBean(AdmittedSessions.class, () -> sessions);
      context.registerBean(
          PlayerCommandHistoryRetentionSweepJob.class,
          () -> new PlayerCommandHistoryRetentionSweepJob(repository, storage, settings));
      context.refresh();
      try {
        assertThat(retentionEntered.await(5, TimeUnit.SECONDS)).isTrue();
        // The new scheduler must not reroute other unqualified scheduled jobs.
        assertThat(context.getBean(TaskScheduler.class))
            .isSameAs(context.getBean("commandHistoryRetentionScheduler"));
        var player = new Player();
        player.assertServed();
        // No authority notice or direct recheck: only the real scheduled
        // admission trigger may notice this synthetic monotonic deadline.
        pass(AdmittedSessions.UNCONFIRMED_LIMIT);
        assertThat(player.ended.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(releaseRetention.getCount()).isOne();
        assertThat(player.reason).isEqualTo(EndReason.UNCONFIRMED);
        assertThat(player.calls).hasValue(1);
        assertThat(sessions.current(player.session)).isEqualTo(new Ended(EndReason.NOT_SERVED));
        admissionTrigger =
            context.getBean("admittedSessionRecheckScheduler", ThreadPoolTaskScheduler.class);
        assertThat(admissionTrigger.getScheduledThreadPoolExecutor().getCorePoolSize()).isOne();
      } finally {
        releaseRetention.countDown();
      }
    }
    assertThat(admissionTrigger.getScheduledThreadPoolExecutor().isShutdown()).isTrue();
  }

  @TestConfiguration(proxyBeanMethods = false)
  @EnableScheduling
  static class ScheduledMethods {}

  private void pass(Duration time) {
    nanos.addAndGet(time.toNanos());
  }

  private final class Player {
    private final UUID account;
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
      this(UUID.randomUUID(), UUID.randomUUID(), continuityExpiresAtMillis);
    }

    private Player(UUID account, UUID tenant, long continuityExpiresAtMillis) {
      this.account = account;
      var identity = mock(CanonicalGameplayBindingIdentity.class);
      when(identity.accountId()).thenReturn(account);
      when(identity.tenantId()).thenReturn(tenant);
      when(identity.issuerId()).thenReturn(GameSessionAccountDelegationProfile.ISSUER);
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
