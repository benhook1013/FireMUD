package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingProvisionalCasEvidence;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.FrozenTransferUnconfirmed;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayRegionCustody.Region;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Custody decisions over a controlled lease owner; the integration suites prove the real grant. */
class OrdinaryGameplayRegionCustodyTest {
  private static final Clock CLOCK = Clock.systemUTC();

  private final CanonicalGameplayRegionLeaseOwner owner =
      mock(CanonicalGameplayRegionLeaseOwner.class);
  private final CanonicalGameplayRegionOwnerTransferCoordinator transfers =
      mock(CanonicalGameplayRegionOwnerTransferCoordinator.class);
  private final CanonicalGameplayBindingIdentity identity =
      mock(CanonicalGameplayBindingIdentity.class);
  private final CanonicalInitialPlayerLocationRequest request =
      CanonicalInitialPlayerLocationRequest.getDefaultInstance();
  private final UUID first = UUID.randomUUID();
  private final UUID second = UUID.randomUUID();
  private final long deadline = CLOCK.millis() + 60_000L;
  private OrdinaryGameplayRegionCustody custody;

  private OrdinaryGameplayRegionCustody custody(
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner, Duration interval) {
    when(identity.tenantId()).thenReturn(UUID.randomUUID());
    when(identity.gameInstanceId()).thenReturn(UUID.randomUUID());
    when(identity.regionId()).thenReturn(UUID.randomUUID());
    when(owner.regionGrantRenewalInterval()).thenReturn(interval);
    custody = new OrdinaryGameplayRegionCustody(owner, transferOwner, CLOCK);
    return custody;
  }

  @AfterEach
  void close() {
    if (custody != null) custody.close();
  }

  @Test
  void laterAndReturningPlayersInstallUnderTheOneCurrentRegionGrant() throws Exception {
    var held = custody(null, Duration.ofHours(1));
    var grant = grant();
    var firstInstalled = installation(first, grant, true);
    var secondInstalled = installation(second, grant, true);
    var returned = installation(first, grant, true);
    when(owner.installForTransition(null, first, request, null, deadline))
        .thenReturn(firstInstalled);
    when(owner.installForTransition(firstInstalled, second, request, null, deadline))
        .thenReturn(secondInstalled);
    when(owner.installForTransition(secondInstalled, first, request, null, deadline))
        .thenReturn(returned);

    assertThat(held.serving(Region.of(identity))).isEmpty();
    assertThat(held.install(identity, first, request, deadline)).isSameAs(firstInstalled);
    assertThat(held.serving(Region.of(identity))).containsSame(firstInstalled);
    assertThat(held.install(identity, second, request, deadline)).isSameAs(secondInstalled);
    assertThat(held.install(identity, first, request, deadline)).isSameAs(returned);
    assertThat(held.serving(Region.of(identity))).containsSame(returned);

    held.release(Region.of(identity));
    assertThat(held.serving(Region.of(identity))).isEmpty();
  }

  @Test
  void concurrentFirstPlayersCreateOnlyOneRegionOwner() throws Exception {
    var held = custody(null, Duration.ofHours(1));
    var grant = grant();
    var firstInstalled = installation(first, grant, true);
    var secondInstalled = installation(second, grant, true);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(owner.installForTransition(null, first, request, null, deadline))
        .thenAnswer(ignored -> {
          entered.countDown();
          assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
          return firstInstalled;
        });
    when(owner.installForTransition(firstInstalled, second, request, null, deadline))
        .thenReturn(secondInstalled);
    try (var players = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var one = players.submit(() -> held.install(identity, first, request, deadline));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      var two = players.submit(() -> held.install(identity, second, request, deadline));
      release.countDown();
      assertThat(one.get(5, TimeUnit.SECONDS)).isSameAs(firstInstalled);
      assertThat(two.get(5, TimeUnit.SECONDS)).isSameAs(secondInstalled);
    }
    verify(owner, never()).installForTransition(null, second, request, null, deadline);
  }

  @Test
  void idleRegionIsRenewedUntilItsGrantIsProvedLost() throws Exception {
    enum RenewalPhase {
      LIVE,
      UNREACHABLE,
      LOST
    }
    var phase = new java.util.concurrent.atomic.AtomicReference<>(RenewalPhase.LIVE);
    var renewed = new CountDownLatch(2);
    var unreachableReads = new CountDownLatch(2);
    var held = custody(null, Duration.ofMillis(20));
    var installed = installation(first, grant(), true);
    when(owner.installForTransition(null, first, request, null, deadline)).thenReturn(installed);
    // Install the answers before starting renewal; never restub a mock used by its worker.
    org.mockito.Mockito.doAnswer(
            ignored -> {
              if (phase.get() != RenewalPhase.LIVE) {
                throw new IllegalStateException("Renewal");
              }
              renewed.countDown();
              return null;
            })
        .when(owner)
        .renewRegionGrant(installed);
    when(owner.isRegionGrantLive(eq(installed), anyLong()))
        .thenAnswer(ignored -> {
          return switch (phase.get()) {
            case LIVE -> true;
            case UNREACHABLE -> {
              unreachableReads.countDown();
              throw new IllegalStateException("Redis");
            }
            case LOST -> false;
          };
        });
    held.install(identity, first, request, deadline);
    assertThat(renewed.await(5, TimeUnit.SECONDS)).isTrue();

    // An unreachable owner is not loss: the region stays held and renewal continues.
    phase.set(RenewalPhase.UNREACHABLE);
    assertThat(unreachableReads.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(held.serving(Region.of(identity))).containsSame(installed);

    phase.set(RenewalPhase.LOST);
    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .until(() -> held.serving(Region.of(identity)).isEmpty());
  }

  @Test
  void staleRenewalLossCannotClearTheReplacementGrantsLossMarker() throws Exception {
    var held = custody(transfers, Duration.ofMillis(20));
    var original = installation(first, grant(), true);
    var replacement = installation(second, grant(), true);
    var third = UUID.randomUUID();
    var oldReadEntered = new CountDownLatch(1);
    var finishOldRead = new CountDownLatch(1);
    var oldRenewal = new java.util.concurrent.atomic.AtomicReference<Thread>();
    when(owner.installForTransition(null, first, request, transfers, deadline))
        .thenReturn(original);
    when(owner.installForTransition(original, second, request, null, deadline))
        .thenThrow(new IllegalStateException("Original lease unavailable"));
    when(owner.installForTransition(null, second, request, transfers, deadline))
        .thenReturn(replacement);
    when(owner.installForTransition(replacement, third, request, null, deadline))
        .thenThrow(new IllegalStateException("Replacement lease unavailable"));
    when(owner.installForTransition(null, third, request, transfers, deadline))
        .thenThrow(new IllegalStateException("Replacement transfer refused"));
    doThrow(new IllegalStateException("Original renewal unavailable"))
        .when(owner)
        .renewRegionGrant(original);
    when(owner.isRegionGrantLive(original, Long.MAX_VALUE))
        .thenAnswer(ignored -> {
          oldRenewal.set(Thread.currentThread());
          oldReadEntered.countDown();
          assertThat(finishOldRead.await(5, TimeUnit.SECONDS)).isTrue();
          return false;
        });
    when(owner.isRegionGrantLive(original, deadline)).thenReturn(false);
    when(owner.isRegionGrantLive(replacement, deadline)).thenReturn(false);

    held.install(identity, first, request, deadline);
    try {
      assertThat(oldReadEntered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(held.install(identity, second, request, deadline)).isSameAs(replacement);
      assertThatThrownBy(() -> held.install(identity, third, request, deadline))
          .hasMessage("Replacement transfer refused");
      assertThat(held.serving(Region.of(identity))).isEmpty();
    } finally {
      finishOldRead.countDown();
    }
    oldRenewal.get().join(5_000);
    assertThat(oldRenewal.get().isAlive()).isFalse();
    assertThat(held.serving(Region.of(identity))).isEmpty();
  }

  @Test
  void heldRegionsTakeTurnsToRenew() throws Exception {
    var held = custody(null, Duration.ofMillis(20));
    var renewed = java.util.concurrent.ConcurrentHashMap.<Installation>newKeySet();
    var running = new java.util.concurrent.atomic.AtomicInteger();
    var mostTogether = new java.util.concurrent.atomic.AtomicInteger();
    var installations = new java.util.ArrayList<Installation>();
    for (int region = 0; region < 4; region++) {
      var other = mock(CanonicalGameplayBindingIdentity.class);
      when(other.tenantId()).thenReturn(UUID.randomUUID());
      when(other.gameInstanceId()).thenReturn(UUID.randomUUID());
      when(other.regionId()).thenReturn(UUID.randomUUID());
      var transition = UUID.randomUUID();
      var installed = installation(transition, grant(), true);
      installations.add(installed);
      org.mockito.Mockito.doAnswer(
              ignored -> {
                mostTogether.accumulateAndGet(running.incrementAndGet(), Math::max);
                Thread.sleep(30);
                running.decrementAndGet();
                renewed.add(installed);
                return null;
              })
          .when(owner)
          .renewRegionGrant(installed);
      when(owner.installForTransition(null, transition, request, null, deadline))
          .thenReturn(installed);
      held.install(other, transition, request, deadline);
    }
    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .until(() -> renewed.containsAll(installations));
    assertThat(mostTogether).hasValue(1);
  }

  @Test
  void lapsedGrantIsRefusedWithoutATransferOwnerAndNeverRecreated() throws Exception {
    var held = custody(null, Duration.ofHours(1));
    var installed = installation(first, grant(), true);
    var lapsed = new IllegalStateException("Lease unavailable");
    when(owner.installForTransition(null, first, request, null, deadline)).thenReturn(installed);
    when(owner.installForTransition(installed, second, request, null, deadline)).thenThrow(lapsed);
    held.install(identity, first, request, deadline);
    for (int attempt = 0; attempt < 2; attempt++) {
      assertThatThrownBy(() -> held.install(identity, second, request, deadline))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED)
          .hasCause(lapsed);
      assertThat(held.serving(Region.of(identity))).isEmpty();
    }
    verify(owner, never()).installForTransition(isNull(), eq(second), any(), any(), anyLong());
  }

  @Test
  void refusalUnderALiveGrantKeepsTheRegionAndNeverStartsATransfer() throws Exception {
    var held = custody(transfers, Duration.ofHours(1));
    var installed = installation(first, grant(), true);
    var refused = new IllegalStateException("Different World placement");
    when(owner.installForTransition(null, first, request, transfers, deadline))
        .thenReturn(installed);
    when(owner.installForTransition(installed, second, request, null, deadline)).thenThrow(refused);
    when(owner.isRegionGrantLive(eq(installed), anyLong())).thenReturn(true);
    held.install(identity, first, request, deadline);
    assertThatThrownBy(() -> held.install(identity, second, request, deadline)).isSameAs(refused);
    assertThat(held.serving(Region.of(identity))).containsSame(installed);
    verify(owner, never()).installForTransition(null, second, request, transfers, deadline);
  }

  @Test
  void lapsedGrantIsReplacedByTheExplicitTransferAndThePlayerIsBoundUnderIt() throws Exception {
    var held = custody(transfers, Duration.ofHours(1));
    var installed = installation(first, grant(), true);
    var replacement = grant();
    var transferred = installation(second, replacement, false);
    var bound = installation(second, replacement, true);
    when(owner.installForTransition(null, first, request, transfers, deadline))
        .thenReturn(installed);
    when(owner.installForTransition(installed, second, request, null, deadline))
        .thenThrow(new IllegalStateException("Lease unavailable"));
    when(owner.installForTransition(null, second, request, transfers, deadline))
        .thenReturn(transferred);
    when(owner.installForTransition(transferred, second, request, null, deadline))
        .thenReturn(bound);
    held.install(identity, first, request, deadline);
    assertThat(held.install(identity, second, request, deadline)).isSameAs(bound);
    assertThat(held.serving(Region.of(identity))).containsSame(bound);
  }

  @Test
  void interruptedTransferResumesWithItsOwnGrantBeforeTheNextInstallation() throws Exception {
    var held = custody(transfers, Duration.ofHours(1));
    var interrupted = mock(FrozenTransferUnconfirmed.class);
    var grant = grant();
    var transferred = installation(first, grant, false);
    var bound = installation(second, grant, true);
    when(owner.installForTransition(null, first, request, transfers, deadline))
        .thenThrow(interrupted);
    when(owner.resumeFrozenTransfer(interrupted, deadline)).thenReturn(transferred);
    when(owner.installForTransition(transferred, second, request, null, deadline))
        .thenReturn(bound);
    assertThatThrownBy(() -> held.install(identity, first, request, deadline))
        .isSameAs(interrupted);
    assertThat(held.serving(Region.of(identity))).isEmpty();
    assertThat(held.install(identity, second, request, deadline)).isSameAs(bound);
    verify(owner, never()).installForTransition(null, second, request, transfers, deadline);
    verify(owner, atLeast(1)).resumeFrozenTransfer(interrupted, deadline);
  }

  private static CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant() {
    return mock(CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant.class);
  }

  private Installation installation(
      UUID transitionId,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
      boolean provisional)
      throws Exception {
    var constructor = Installation.class.getDeclaredConstructors()[0];
    constructor.setAccessible(true);
    return (Installation)
        constructor.newInstance(
            owner,
            transitionId,
            request,
            provisional ? mock(CanonicalGameplayBindingProvisionalCasEvidence.class) : null,
            null,
            null,
            null,
            grant,
            null,
            null);
  }
}
