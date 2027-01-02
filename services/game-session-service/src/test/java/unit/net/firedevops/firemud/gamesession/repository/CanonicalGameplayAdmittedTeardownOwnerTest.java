package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.lettuce.core.RedisClient;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown.Outcome;
import net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAdmittedTeardownRepository.Work;
import org.jooq.DSLContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CanonicalGameplayAdmittedTeardownOwnerTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void sweepDefersBusyIssuerStepButForegroundRetries(boolean retirementBusy) {
    UUID blocked = new UUID(0, 1);
    UUID unrelated = new UUID(0, 2);
    var connected = Set.of(new UUID(0, 3));
    Work blockedWork = work(State.SETTLING);
    Work unrelatedWork = work(State.SETTLING);
    Work blockedTerminal = work(State.TERMINAL);
    Work unrelatedTerminal = work(State.TERMINAL);
    var receipt = mock(FinalizedCapacityTerminalReceipt.class);
    var delivery = mock(CanonicalGameplayAdmittedTeardownOwner.ReceiptDelivery.class);
    var busy =
        new IllegalStateException(
            new CanonicalGameplayIssuerPartitionBusyException(
                "Another mutation owns this partition"));

    try (var teardownOwners = mockConstruction(CanonicalGameplayAdmittedTeardownRepository.class);
        var physicalOwners = mockConstruction(CanonicalGameplayAdmittedTeardownRedisOwner.class);
        var releaseOwners =
            mockConstruction(CanonicalGameplayIssuerBindingLocalReleaseOperationRepository.class);
        var releaseRedisOwners =
            mockConstruction(CanonicalGameplayIssuerBindingLocalReleaseRedisOwner.class);
        var retirementOwners =
            mockConstruction(
                CanonicalGameplayIssuerBindingLocalRetirementOperationRepository.class);
        var retirementRedisOwners =
            mockConstruction(CanonicalGameplayIssuerBindingLocalRetirementRedisOwner.class)) {
      var owner =
          new CanonicalGameplayAdmittedTeardownOwner(
              mock(DSLContext.class),
              mock(RedisClient.class),
              RedisScriptCatalog.fromContributions(List.of()),
              mock(CanonicalGameplayTenantGameplayTagRepository.class),
              mock(
                  CanonicalGameplayIssuerBootstrapPartitionRedisOwner.CurrentIssuerStateSource
                      .class),
              delivery,
              () -> connected,
              Clock.systemUTC());
      var teardowns = teardownOwners.constructed().getFirst();
      var physical = physicalOwners.constructed().getFirst();
      var releases = releaseOwners.constructed().getFirst();
      var releaseRedis = releaseRedisOwners.constructed().getFirst();
      var retirements = retirementOwners.constructed().getFirst();
      var retirementRedis = retirementRedisOwners.constructed().getFirst();
      var release = mock(CanonicalGameplayIssuerBindingLocalReleaseOperation.class);
      var retirement = mock(CanonicalGameplayIssuerBindingLocalRetirementOperation.class);
      when(teardowns.claim(eq(Duty.RELEASE), anyLong(), eq(connected)))
          .thenReturn(blocked)
          .thenReturn(unrelated)
          .thenReturn(null);
      when(teardowns.claimReceipt(blocked)).thenReturn(true);
      when(blockedWork.transitionId()).thenReturn(blocked);
      when(unrelatedWork.transitionId()).thenReturn(unrelated);
      when(teardowns.read(blocked)).thenReturn(blockedWork, blockedWork, blockedTerminal);
      when(teardowns.read(unrelated)).thenReturn(unrelatedWork, unrelatedTerminal);
      when(teardowns.retainedReceipt(blockedTerminal)).thenReturn(receipt);
      when(releases.prepareOrResume(unrelated)).thenReturn(release);
      when(retirements.prepareOrResume(unrelated)).thenReturn(retirement);
      if (retirementBusy) {
        when(releases.prepareOrResume(blocked)).thenReturn(release);
        when(retirements.prepareOrResume(blocked)).thenThrow(busy, busy).thenReturn(retirement);
      } else {
        when(releases.prepareOrResume(blocked)).thenThrow(busy, busy).thenReturn(release);
        when(retirements.prepareOrResume(blocked)).thenReturn(retirement);
      }

      // Even a busy step that would succeed on immediate retry must yield to unrelated work.
      assertThat(owner.resumeUnfinished()).isOne();
      verify(releases).prepareOrResume(blocked);
      if (retirementBusy) {
        verify(retirements).prepareOrResume(blocked);
      } else {
        verify(retirements, never()).prepareOrResume(blocked);
      }
      verify(teardowns, never()).complete(blockedWork);
      verify(teardowns).complete(unrelatedWork);
      verify(physical).retireRegionBinding(unrelatedWork);
      verifyNoInteractions(delivery);

      // Direct logout uses the same retained identity and still retries temporary contention.
      assertThat(owner.end(blocked)).isEqualTo(Outcome.ENDED);
      if (retirementBusy) {
        verify(retirements, times(3)).prepareOrResume(blocked);
      } else {
        verify(releases, times(3)).prepareOrResume(blocked);
      }
      verify(physical, times(2)).retireRegionBinding(blockedWork);
      verify(releaseRedis, times(retirementBusy ? 3 : 2)).releaseAndRead(release);
      verify(retirementRedis, times(2)).retireAndRead(retirement);
      verify(teardowns).complete(blockedWork);
      verify(delivery).deliver(receipt);
      verify(teardowns).retire(blockedTerminal);
    }
  }

  private static Work work(State state) {
    Work work = mock(Work.class);
    when(work.state()).thenReturn(state);
    when(work.logoutId()).thenReturn(UUID.randomUUID());
    return work;
  }
}
