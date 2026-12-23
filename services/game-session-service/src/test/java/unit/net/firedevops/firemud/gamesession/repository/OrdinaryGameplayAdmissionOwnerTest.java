package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.Test;

/** Controlled owner-boundary cases, not positive runtime or owner-custody proof. */
class OrdinaryGameplayAdmissionOwnerTest {
  private static final class Fixture {
    final CurrentJoin join = mock(CurrentJoin.class);
    final DirectTextAuthenticatedLobbyScope scope = mock(DirectTextAuthenticatedLobbyScope.class);
    final CanonicalGameplayLoginResult login = mock(CanonicalGameplayLoginResult.class);
    final CanonicalPlayableTarget target = mock(CanonicalPlayableTarget.class);
    final CanonicalGameplayRegionBindingBridgeOwner bridge =
        mock(CanonicalGameplayRegionBindingBridgeOwner.class);
    final AccountGameplayAdmissionLeaseClient leases = mock(AccountGameplayAdmissionLeaseClient.class);
    final CanonicalGameplayOriginalNewFinalAdmissionCoordinator coordinator =
        mock(CanonicalGameplayOriginalNewFinalAdmissionCoordinator.class);
    final CanonicalGameplayOriginalNewFinalAdmissionReadRepository reader =
        mock(CanonicalGameplayOriginalNewFinalAdmissionReadRepository.class);
    final UUID account = UUID.randomUUID();

    Fixture() {
      var evidence = mock(CanonicalGameplayLoginResult.NonSecretEvidence.class);
      when(evidence.accountId()).thenReturn(account);
      when(login.evidence()).thenReturn(evidence);
      when(join.scope()).thenReturn(scope);
      when(join.requestId()).thenReturn(UUID.randomUUID());
      when(scope.recordId()).thenReturn(UUID.randomUUID());
      when(scope.evidence()).thenReturn(evidence);
      when(scope.publicTarget()).thenReturn(target);
    }

    OrdinaryGameplayAdmissionOwner owner(OrdinaryGameplayAdmissionOwner.PreparationOwner prepare) {
      return new OrdinaryGameplayAdmissionOwner(
          prepare, bridge, leases, coordinator, reader, Clock.systemUTC(), 60_000);
    }
  }

  @Test
  void unresolvedPreparationRetainsOneExactAttemptAndNeverProducesAdmission() {
    var f = new Fixture();
    var calls = new AtomicInteger();
    var owner =
        f.owner((attempt, join, login, current) -> {
          calls.incrementAndGet();
          throw new IllegalStateException("ordinary preparation unavailable");
        });
    var attempt = owner.begin(f.join);
    var request = attempt.requestId();
    var transition = attempt.transitionId();
    var session = attempt.sessionId();
    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
          .isInstanceOf(IllegalStateException.class);
      assertThat(attempt.requestId()).isEqualTo(request);
      assertThat(attempt.transitionId()).isEqualTo(transition);
      assertThat(attempt.sessionId()).isEqualTo(session);
      assertThat(
              owner.recoverAdmitted(
                  attempt, f.scope, f.join.requestId(), f.login, () -> true))
          .isEmpty();
    }
    assertThat(calls.get()).isEqualTo(2);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> false))
        .isInstanceOf(IllegalStateException.class);
    assertThat(calls.get()).isEqualTo(2);
  }

  @Test
  void lostFinalReplyRetainsOriginalAndRefusesRedispatchOrMenuRecoveryAfterExpiry() {
    var f = new Fixture();
    var owner = f.owner((attempt, join, login, current) -> {
      throw new AssertionError("Original preparation cannot be restarted");
    });
    var attempt = owner.begin(f.join);
    var transition = attempt.transitionId();
    var session = attempt.sessionId();
    var request = attempt.requestId();
    var dispatches = new AtomicInteger();
    var lostReply = new IllegalStateException("Final owner reply lost");
    assertThatThrownBy(() -> attempt.completeOnce(() -> {
      dispatches.incrementAndGet();
      throw lostReply;
    })).isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class)
        .hasCause(lostReply);

    // Once the original lobby authority has expired, recovery may not recreate it,
    // redispatch the operation, or treat an earlier local FINAL as Account confirmation.
    when(f.scope.original()).thenThrow(new IllegalStateException("Original authority expired"));
    assertThatThrownBy(() ->
        owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    assertThatThrownBy(() -> attempt.completeOnce(() -> {
      dispatches.incrementAndGet();
      throw new AssertionError("Uncertain original must not redispatch");
    })).isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    assertThat(dispatches.get()).isEqualTo(1);
    assertThat(attempt.transitionId()).isEqualTo(transition);
    assertThat(attempt.sessionId()).isEqualTo(session);
    assertThat(attempt.requestId()).isEqualTo(request);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void ordinaryAdmissionCannotPromoteFixturePlacement() {
    var f = new Fixture();
    var owner =
        f.owner((attempt, join, login, current) -> {
          var decision = mock(CanonicalGameplayAdmissionDecision.class);
          var candidate = mock(CanonicalGameplayBindingIdentity.class);
          var character = UUID.randomUUID();
          when(decision.requestId()).thenReturn(attempt.requestId());
          when(decision.bindingDecisionId()).thenReturn(attempt.transitionId());
          when(decision.candidate()).thenReturn(candidate);
          when(decision.targetEvidence()).thenReturn(f.target);
          when(candidate.sessionId()).thenReturn(attempt.sessionId().toString());
          when(candidate.accountId()).thenReturn(f.account);
          when(candidate.characterId()).thenReturn(character);
          return new OrdinaryGameplayAdmissionOwner.PreparedOriginal(
              decision,
              CanonicalInitialPlayerLocationRequest.newBuilder()
                  .setSchemaVersion(3)
                  .setCanonicalAccountUuid(f.account.toString())
                  .setCharacterUuid(character.toString())
                  .build(),
              mock(CanonicalGameplayRegionLeaseOwner.Installation.class),
              () -> mock(TenantCapacityAdmission.Request.class));
        });
    var attempt = owner.begin(f.join);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }
}
