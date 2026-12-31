package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.OperationDeadline;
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
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner) {
    when(identity.tenantId()).thenReturn(UUID.randomUUID());
    when(identity.gameInstanceId()).thenReturn(UUID.randomUUID());
    when(identity.regionId()).thenReturn(UUID.randomUUID());
    custody = new OrdinaryGameplayRegionCustody(owner, transferOwner, CLOCK);
    return custody;
  }

  @AfterEach
  void close() {
    if (custody != null) custody.close();
  }

  @Test
  void playWaitsForASlowRestartWithinItsOriginalDeadline() {
    var installed = mock(CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant.class);
    long start = System.nanoTime();
    assertThat(
            CanonicalGameplayRegionLeaseOwner.awaitScheduledGrant(
                CLOCK,
                OperationDeadline.start(CLOCK, deadline),
                () ->
                    System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(300)
                        ? Optional.empty()
                        : Optional.of(installed)))
        .isSameAs(installed);
  }

  @Test
  void restartDoesNotExtendPlayOrAcceptALateGrant() {
    var limit = OperationDeadline.start(CLOCK, CLOCK.millis() + 50);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionLeaseOwner.awaitScheduledGrant(CLOCK, limit, Optional::empty))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RegionStartingException.class);
    assertThatThrownBy(() ->
            CanonicalGameplayRegionLeaseOwner.awaitScheduledGrant(
                CLOCK,
                limit,
                () -> {
                  throw new AssertionError("Expired PLAY asked again");
                }))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RegionStartingException.class);
  }

  @Test
  void expiredOrCancelledConfirmationCannotStartASchedulerRead() {
    var scheduler = mock(RegionalLeaseOwner.class);
    var held = grant();
    assertThatThrownBy(() ->
            CanonicalGameplayRegionLeaseOwner.schedulerRead(
                CLOCK,
                OperationDeadline.start(CLOCK, CLOCK.millis()),
                () -> scheduler.isActive(held)))
        .isInstanceOf(IllegalStateException.class);
    try (var context = io.grpc.Context.current().withCancellation()) {
      context.cancel(null);
      assertThatThrownBy(() ->
              context.call(() ->
                  CanonicalGameplayRegionLeaseOwner.schedulerRead(
                      CLOCK,
                      OperationDeadline.start(CLOCK, deadline),
                      () -> scheduler.isActive(held))))
          .isInstanceOf(IllegalStateException.class);
    }
    verifyNoInteractions(scheduler);
  }

  @Test
  void aBlockedProbeCannotHoldPlayPastItsDeadline() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    var late = grant();
    var limit =
        OperationDeadline.start(CLOCK, Long.MAX_VALUE)
            .withLimit(Deadline.after(1, TimeUnit.SECONDS));
    long start = System.nanoTime();
    try {
      assertThatThrownBy(() ->
              CanonicalGameplayRegionLeaseOwner.awaitScheduledGrant(
                  CLOCK,
                  limit,
                  () -> {
                    entered.countDown();
                    try {
                      release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException cancelled) {
                      interrupted.countDown();
                      Thread.currentThread().interrupt();
                    }
                    return Optional.of(late);
                  }))
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.RegionStartingException.class);
      assertThat(entered.getCount()).isZero();
      assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(4));
      assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
    } finally {
      release.countDown();
    }
  }

  @Test
  void laterAndReturningPlayersInstallUnderTheOneCurrentRegionGrant() throws Exception {
    var held = custody(null);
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
  void latePlayReleaseOnlyDropsItsOwnReferenceAfterSchedulerHandoff() throws Exception {
    var held = custody(null);
    var grant = grant();
    var recipient = mock(RegionalLeaseOwner.class);
    var installed = installation(first, grant, true);
    when(owner.installForTransition(null, first, request, null, deadline)).thenReturn(installed);
    held.install(identity, first, request, deadline).grant.handoffTo(recipient);
    org.mockito.Mockito.clearInvocations(grant, recipient);
    held.release(Region.of(identity));
    assertThat(held.serving(Region.of(identity))).isEmpty();
    verifyNoInteractions(grant, recipient);
  }

  @Test
  void aSecondPlayDuringSettlementCannotStrandTheGrantForTheThirdPlayer() throws Exception {
    var scheduler = mock(RegionalLeaseOwner.class);
    when(owner.scheduler()).thenReturn(scheduler);
    var held = custody(transfers);
    var region = Region.of(identity);
    var grant = grant();
    var previous = installation(first, grant, true);
    when(owner.installForTransition(null, first, request, transfers, deadline))
        .thenReturn(previous);
    held.handoff(region, held.install(identity, first, request, deadline));

    when(owner.isRegionGrantLive(previous, deadline)).thenReturn(true);
    assertThatThrownBy(() -> held.install(identity, second, request, deadline))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RegionStartingException.class);
    verify(owner, never()).installForTransition(null, second, request, transfers, deadline);
    assertThat(held.serving(region)).containsSame(previous);

    var source = mock(CanonicalGameplayRegionRuntimeStatusRepository.Source.class);
    when(source.tenantId()).thenReturn(region.tenantId());
    when(source.gameInstanceId()).thenReturn(region.gameInstanceId());
    when(source.regionId()).thenReturn(region.regionId());
    when(scheduler.isActive(grant)).thenReturn(true);
    var play = Deadline.after(1, TimeUnit.SECONDS);
    held.awaitRestart(source, 1, play);
    verify(owner).awaitRestart(source, 1, play, grant);
    var third = UUID.randomUUID();
    var installed = installation(third, grant, true);
    when(owner.installForTransition(previous, third, request, null, deadline))
        .thenReturn(installed);
    assertThat(held.install(identity, third, request, deadline)).isSameAs(installed);
    held.handoff(region, installed);
    verify(grant).handoffTo(scheduler);
  }

  @Test
  void aStalledHandoffReadEndsAtItsLimitAndTheSameHandoffCanBeRepeated() throws Exception {
    var scheduler = mock(RegionalLeaseOwner.class);
    when(owner.scheduler()).thenReturn(scheduler);
    var held = custody(transfers);
    var region = Region.of(identity);
    var installed = installation(first, grant(), true);
    when(owner.installForTransition(null, first, request, transfers, deadline))
        .thenReturn(installed);
    when(owner.isRegionGrantLive(eq(installed), anyLong()))
        .thenThrow(new IllegalStateException("No time left to ask"));
    var release = new CountDownLatch(1);
    when(scheduler.isActive(installed.grant))
        .thenAnswer(call -> {
          assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
          return false;
        })
        .thenReturn(false);
    held.install(identity, first, request, deadline);
    long start = System.nanoTime();
    try {
      assertThatThrownBy(() -> held.handoff(region, installed))
          .isInstanceOf(IllegalStateException.class);
      assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(5));
    } finally {
      release.countDown();
    }
    assertThat(held.serving(region)).containsSame(installed);
    verify(installed.grant, never()).handoffTo(scheduler);

    held.handoff(region, installed);
    verify(installed.grant).handoffTo(scheduler);
  }

  @Test
  void afterTakeoverOnlyTheNewSchedulerGrantMayServePlay() throws Exception {
    var scheduler = mock(RegionalLeaseOwner.class);
    when(owner.scheduler()).thenReturn(scheduler);
    var held = custody(transfers);
    var previous = installation(first, grant(), true);
    var replacement = installation(second, grant(), true);
    when(owner.installForTransition(null, first, request, transfers, deadline))
        .thenReturn(previous);
    when(owner.installForTransition(null, second, request, transfers, deadline))
        .thenReturn(replacement);
    when(scheduler.isActive(replacement.grant)).thenReturn(true);
    var region = Region.of(identity);
    held.handoff(region, held.install(identity, first, request, deadline));
    held.handoff(region, previous);
    verify(previous.grant).handoffTo(scheduler);
    held.handoff(region, held.install(identity, second, request, deadline));
    verify(owner, never()).installForTransition(previous, second, request, null, deadline);
    verify(replacement.grant, never()).handoffTo(scheduler);
    assertThat(held.serving(region)).containsSame(replacement);
    assertThatThrownBy(() -> held.handoff(region, previous))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void concurrentFirstPlayersCreateOnlyOneRegionOwner() throws Exception {
    var held = custody(null);
    var scheduler = mock(RegionalLeaseOwner.class);
    when(owner.scheduler()).thenReturn(scheduler);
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
      var oneHandoff = players.submit(() -> held.handoff(Region.of(identity), firstInstalled));
      var twoHandoff = players.submit(() -> held.handoff(Region.of(identity), secondInstalled));
      oneHandoff.get(5, TimeUnit.SECONDS);
      twoHandoff.get(5, TimeUnit.SECONDS);
      verify(grant).handoffTo(scheduler);
    }
    verify(owner, never()).installForTransition(null, second, request, null, deadline);
  }

  @Test
  void lapsedGrantIsRefusedWithoutATransferOwnerAndNeverRecreated() throws Exception {
    var held = custody(null);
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
    var held = custody(transfers);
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
    var held = custody(transfers);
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
    var held = custody(transfers);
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
