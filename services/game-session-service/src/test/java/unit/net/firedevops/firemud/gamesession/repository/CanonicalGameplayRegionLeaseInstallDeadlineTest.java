package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CanonicalGameplayRegionLeaseInstallDeadlineTest {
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
