package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.grpc.Deadline;
import java.time.Clock;
import java.time.Duration;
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
    var handoff = stoppedTickerDeadline();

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
  void rejectsSubmillisecondLiveGrantInsteadOfExtendingAuthority() {
    assertThatThrownBy(() ->
            leaseOwner(Duration.ofNanos(1))
                .renewedInstallationDeadline(
                    OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE)))
        .isInstanceOf(IllegalStateException.class);
  }

  private static OperationDeadline stoppedTickerDeadline() {
    return tickerDeadline(new AtomicLong());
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
