package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import org.junit.jupiter.api.Test;

class CanonicalGameplayRegionLeaseInstallDeadlineTest {
  @Test
  void shortGrantBoundsInstallBeforeLongerHandoffBudget() {
    var leaseOwner = leaseOwner(Duration.ofMillis(100));
    var handoff = OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE);

    var installation = leaseOwner.renewedInstallationDeadline(handoff);

    assertThat(installation.remainingNanos())
        .isPositive()
        .isLessThanOrEqualTo(Duration.ofMillis(100).toNanos());
  }

  @Test
  void longerGrantNeverExtendsHandoffBudget() {
    var leaseOwner = leaseOwner(Duration.ofSeconds(30));
    var handoff =
        OperationDeadline.start(
            Clock.systemUTC(), System.currentTimeMillis() + Duration.ofSeconds(1).toMillis());
    long handoffRemainingNanos = handoff.remainingNanos();

    var installation = leaseOwner.renewedInstallationDeadline(handoff);

    assertThat(installation.remainingNanos())
        .isPositive()
        .isLessThanOrEqualTo(handoffRemainingNanos);
  }

  @Test
  void rejectsSubmillisecondLiveGrantInsteadOfExtendingAuthority() {
    assertThatThrownBy(() ->
            leaseOwner(Duration.ofNanos(1))
                .renewedInstallationDeadline(
                    OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE)))
        .isInstanceOf(IllegalStateException.class);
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
