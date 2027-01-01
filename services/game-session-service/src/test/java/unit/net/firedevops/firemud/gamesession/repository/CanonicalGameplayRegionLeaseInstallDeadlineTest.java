package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CanonicalGameplayRegionLeaseInstallDeadlineTest {
  @Test
  void interruptedWaiterDoesNotReleaseAStillRunningRenewal() throws Exception {
    var redis = mock(RedisClient.class);
    var catalog = mock(RedisScriptCatalog.class);
    var owner = new CanonicalGameplayRegionLeaseRedisOwner(redis, mock(RedisURI.class), catalog);
    var grant = mock(CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant.class);
    var entered = new CountDownLatch(1);
    var finish = new CompletableFuture<Void>();
    // Block local descriptor loading, before any connection or server operation.
    when(catalog.require(CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_ID))
        .thenAnswer(call -> {
          entered.countDown();
          finish.join();
          throw new IllegalStateException("Descriptor unavailable");
        });
    var failed = new CompletableFuture<RuntimeException>();
    var caller =
        Thread.startVirtualThread(() -> {
          try {
            owner
                .forHandoffDeadline(Clock.systemUTC(), Long.MAX_VALUE)
                .renew(grant, Duration.ofSeconds(1));
          } catch (RuntimeException failure) {
            failed.complete(failure);
          }
        });
    try {
      assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
      caller.interrupt();
      assertThat(caller.join(Duration.ofSeconds(2))).isTrue();
      assertThat(failed.getNow(null))
          .isInstanceOf(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
      assertThat(renewals(grant)).isOne();
    } finally {
      finish.complete(null);
      org.awaitility.Awaitility.await()
          .atMost(3, TimeUnit.SECONDS)
          .until(() -> renewals(grant) == 0);
    }
    verifyNoInteractions(redis);
  }

  @Test
  void expiredRenewalLeavesNoWorkerCount() {
    var redis = mock(RedisClient.class);
    var catalog = mock(RedisScriptCatalog.class);
    var owner = new CanonicalGameplayRegionLeaseRedisOwner(redis, mock(RedisURI.class), catalog);
    var grant = mock(CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant.class);
    assertThatThrownBy(() ->
            owner.forHandoffDeadline(Clock.systemUTC(), 1L).renew(grant, Duration.ofSeconds(1)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(renewals(grant)).isZero();
    verifyNoInteractions(redis, catalog);
  }

  private static int renewals(CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant) {
    synchronized (grant) {
      return (int) Objects.requireNonNull(ReflectionTestUtils.getField(grant, "renewing"));
    }
  }

  @Test
  void shortGrantBoundsInstallBeforeLongerHandoffBudget() {
    var leaseOwner = leaseOwner(Duration.ofMillis(100));
    var elapsedNanos = new AtomicLong();
    var handoff = tickerDeadline(elapsedNanos);
    elapsedNanos.set(Duration.ofMillis(250).toNanos());

    var installation = leaseOwner.renewedInstallationDeadline(handoff);

    assertThat(installation.remainingNanos()).isEqualTo(Duration.ofMillis(100).toNanos());
  }

  @Test
  void longerGrantNeverExtendsHandoffBudget() {
    var leaseOwner = leaseOwner(Duration.ofSeconds(2));
    var elapsedNanos = new AtomicLong();
    var handoff = tickerDeadline(elapsedNanos).withElapsedLimit(Duration.ofSeconds(1));
    elapsedNanos.set(Duration.ofMillis(250).toNanos());

    var installation = leaseOwner.renewedInstallationDeadline(handoff);

    assertThat(installation.remainingNanos()).isEqualTo(Duration.ofMillis(750).toNanos());
    assertThat(installation.toGrpcDeadline()).isEqualTo(handoff.toGrpcDeadline());
  }

  @Test
  void readinessRechecksTheHandedOffGrantBeforeSeekingAFreshTransfer() {
    var scheduler = mock(RegionalLeaseOwner.class);
    var leaseOwner = leaseOwner(Duration.ofSeconds(1)).scheduledBy(scheduler);
    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    var held = mock(CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant.class);
    when(held.regionEpoch()).thenReturn(1L);
    when(scheduler.isActive(held)).thenReturn(true);
    leaseOwner.awaitRestart(source, 1, Deadline.after(2, TimeUnit.SECONDS), held);
    verify(scheduler).isActive(held);
    verify(scheduler, never()).forTransfer(any(), anyLong(), any());
  }

  @Test
  void rejectsSubmillisecondLiveGrantInsteadOfExtendingAuthority() {
    assertThatThrownBy(() ->
            leaseOwner(Duration.ofNanos(1))
                .renewedInstallationDeadline(
                    OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE)))
        .isInstanceOf(IllegalStateException.class);
  }

  private static OperationDeadline tickerDeadline(AtomicLong elapsedNanos) {
    return ReflectionTestUtils.invokeMethod(
        OperationDeadline.class,
        "testing",
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return elapsedNanos.get();
          }
        });
  }

  private static CanonicalGameplayRegionLeaseOwner leaseOwner(Duration ttl) {
    return new CanonicalGameplayRegionLeaseOwner(
        mock(CanonicalGameplayBindingInventoryRepository.class),
        mock(CanonicalGameplayRegionRuntimeStatusRepository.class),
        mock(CanonicalGameplayRegionLeaseRedisOwner.class),
        mock(CanonicalGameplayRegionIncarnationSource.class),
        mock(CanonicalInitialPlayerLocationRegionResolver.class),
        mock(RuntimeIdentity.class),
        ttl,
        Clock.systemUTC());
  }
}
