package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient.RuntimeActorReference;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationOutcome;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Owner-boundary refusals with stand-in owners; it proves no real placement or admission. */
class OrdinaryDevAdmissionPreparationOwnerTest {
  private static final Deadline PREPARATION = Deadline.after(5, TimeUnit.MINUTES);

  private final CanonicalPlayableTarget target = target();

  @Test
  void theSameAssignmentAlwaysAsksWorldForTheSamePlacement() {
    var actor = actor();
    var first = OrdinaryDevPreseededPlacementRequest.build(target, actor);
    assertThat(OrdinaryDevPreseededPlacementRequest.build(target, actor)).isEqualTo(first);
    assertThat(first.getSchemaVersion()).isEqualTo(1);
    assertThat(first.hasPlayerCreatedOrigin()).isFalse();
    assertThat(first.getCharacterUuid()).isEqualTo(actor.characterUuid().toString());
    assertThat(first.getActiveLifecycleEpoch()).isEqualTo(target.activeWorldEpoch());
    assertThat(OrdinaryDevPreseededPlacementRequest.build(target, actor()))
        .extracting(request -> request.getPlacementOperationUuid())
        .isNotEqualTo(first.getPlacementOperationUuid());

    var foreign = actor();
    when(foreign.matchesWorldRequest(any())).thenReturn(false);
    assertThatThrownBy(() -> OrdinaryDevPreseededPlacementRequest.build(target, foreign))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void onlyAnAppliedPlacementThatWorldReadsBackUnchangedIsAccepted() {
    var applied =
        CanonicalInitialPlayerLocationResponse.newBuilder()
            .setOutcome(
                CanonicalInitialPlayerLocationOutcome
                    .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED)
            .setPrivateRuntimeRoomKey("7")
            .build();
    OrdinaryDevAdmissionPreparationOwner.requireApplied(applied, applied);
    assertThatThrownBy(() ->
            OrdinaryDevAdmissionPreparationOwner.requireApplied(
                applied, applied.toBuilder().setPrivateRuntimeRoomKey("8").build()))
        .isInstanceOf(IllegalStateException.class);
    var conflict =
        applied.toBuilder()
            .setOutcome(
                CanonicalInitialPlayerLocationOutcome
                    .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_CONFLICT)
            .build();
    assertThatThrownBy(
            () -> OrdinaryDevAdmissionPreparationOwner.requireApplied(conflict, conflict))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void theOriginalLoginAndJoinBoundThePreparation() {
    var clock = mock(Clock.class);
    when(clock.millis()).thenReturn(10_000L);
    assertThat(
            OrdinaryDevAdmissionPreparationOwner.deadline(9L, Instant.ofEpochMilli(60_000L), clock)
                .isExpired())
        .isTrue();
    assertThat(
            OrdinaryDevAdmissionPreparationOwner.deadline(60L, Instant.ofEpochMilli(9_999L), clock)
                .isExpired())
        .isTrue();
    assertThat(
            OrdinaryDevAdmissionPreparationOwner.deadline(60L, Instant.ofEpochMilli(60_000L), clock)
                .isExpired())
        .isFalse();
  }

  @Test
  void onlyAnOpenBarrierOfThisLoginAndRealmLetsAPlayerIn() {
    var f = new AccountFixture();
    f.barrier(mock(CanonicalGameplayAccountInitialOpenProof.CurrentOpen.class));
    var remaining = Deadline.after(3, TimeUnit.SECONDS);
    f.owner.requireInitialOpen(f.join, f.login, f.registration, remaining);
    var order = inOrder(f.initial, f.barrier);
    order.verify(f.initial).loadTrust();
    order.verify(f.initial).owner(eq(f.registration), any(), any(), eq(remaining), any());
    order
        .verify(f.barrier)
        .verifyOrInitialize(
            f.original,
            f.login,
            target.canonicalTenantId(),
            target.playableStateNamespaceId(),
            remaining);
    verifyNoInteractions(f.entitlements);
  }

  @ParameterizedTest
  @EnumSource(CanonicalGameplayAccountInitialOpenProof.Reason.class)
  void everyRefusedBarrierRefusesThePlayer(CanonicalGameplayAccountInitialOpenProof.Reason reason) {
    var f = new AccountFixture();
    f.barrier(refused(reason));
    assertThatThrownBy(
            () -> f.owner.requireInitialOpen(f.join, f.login, f.registration, PREPARATION))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void everyMissingEntitlementFactRefusesANewAdmission() {
    var f = new AccountFixture();
    var evidence =
        mock(
            RuntimePlayerAdmissionEntitlementEvidence.class,
            org.mockito.Mockito.RETURNS_DEEP_STUBS);
    when(f.entitlements.read(
            any(DirectTextAuthenticatedLobbyScope.class), any(), any(), any(), any(), any()))
        .thenReturn(evidence);
    Map<String, Object> entitled =
        Map.of("gameplayAvailable", true, "allowNewGameplayBindings", true);
    when(evidence.membershipSource().gameplayAdmissionAllowed()).thenReturn(true);
    when(evidence.fields()).thenReturn(entitled);
    var id = UUID.randomUUID();
    assertThat(f.owner.requireEntitlement(f.join, f.login, id, () -> true)).isSameAs(evidence);
    org.assertj.core.api.ThrowableAssert.ThrowingCallable read =
        () -> f.owner.requireEntitlement(f.join, f.login, id, () -> true);
    for (String flag : entitled.keySet()) {
      for (Boolean denied : new Boolean[] {null, false}) {
        var fields = new java.util.HashMap<>(entitled);
        if (denied == null) fields.remove(flag);
        else fields.put(flag, denied);
        when(evidence.fields()).thenReturn(fields);
        assertThatThrownBy(read)
            .as("%s=%s", flag, denied)
            .isInstanceOf(IllegalStateException.class);
      }
    }
    when(evidence.fields()).thenReturn(entitled);
    when(evidence.membershipSource().gameplayAdmissionAllowed()).thenReturn(false);
    assertThatThrownBy(read).isInstanceOf(IllegalStateException.class);
    when(evidence.membershipSource().gameplayAdmissionAllowed()).thenReturn(true);
    when(evidence.isRunOwnedFixtureSource()).thenReturn(true);
    assertThatThrownBy(read).isInstanceOf(IllegalStateException.class);
  }

  private final class AccountFixture {
    final AccountPlayerAdmissionEntitlementClient entitlements =
        mock(AccountPlayerAdmissionEntitlementClient.class);
    final OrdinaryFirstWalkInitialAccountBarrierObservationSource initial =
        mock(OrdinaryFirstWalkInitialAccountBarrierObservationSource.class);
    final CanonicalGameplayAccountInitialBarrierRedisOwner barrier =
        mock(CanonicalGameplayAccountInitialBarrierRedisOwner.class);
    final Identity registration = mock(Identity.class);
    final CurrentJoin join = mock(CurrentJoin.class);
    final DirectTextAuthenticatedLobbyScope scope = mock(DirectTextAuthenticatedLobbyScope.class);
    final InitialGameplayLoginAttemptCoordinates original =
        mock(InitialGameplayLoginAttemptCoordinates.class);
    final CanonicalGameplayLoginResult login = mock(CanonicalGameplayLoginResult.class);
    final OrdinaryDevCurrentJoinAccountOwner owner =
        new OrdinaryDevCurrentJoinAccountOwner(entitlements, initial);

    AccountFixture() {
      var evidence = mock(CanonicalGameplayLoginResult.NonSecretEvidence.class);
      when(evidence.accountId()).thenReturn(UUID.randomUUID());
      when(login.evidence()).thenReturn(evidence);
      when(join.scope()).thenReturn(scope);
      when(scope.publicTarget()).thenReturn(target);
      when(scope.original()).thenReturn(original);
      when(initial.owner(any(), any(), any(), any(), any())).thenReturn(barrier);
    }

    void barrier(CanonicalGameplayAccountInitialOpenProof proof) {
      when(barrier.verifyOrInitialize(any(), any(), any(), any(), any(Deadline.class)))
          .thenReturn(proof);
    }
  }

  private static CanonicalGameplayAccountInitialOpenProof refused(
      CanonicalGameplayAccountInitialOpenProof.Reason reason) {
    var refused = mock(CanonicalGameplayAccountInitialOpenProof.Refused.class);
    when(refused.reason()).thenReturn(reason);
    return refused;
  }

  private static CanonicalPlayableTarget target() {
    var target = mock(CanonicalPlayableTarget.class);
    when(target.holdId()).thenReturn(UUID.randomUUID());
    when(target.holdFence()).thenReturn(UUID.randomUUID());
    when(target.initialAdmissionRequestId()).thenReturn("launch");
    when(target.initialAdmissionRequestDigest()).thenReturn("a".repeat(64));
    when(target.activeWorldEpoch()).thenReturn(3L);
    when(target.ownerProofDigest()).thenReturn("sha256:" + "b".repeat(64));
    when(target.pointerVersion()).thenReturn(1L);
    when(target.auditEventId()).thenReturn(9L);
    when(target.canonicalTenantId()).thenReturn(UUID.randomUUID());
    when(target.playableStateNamespaceId()).thenReturn(UUID.randomUUID());
    return target;
  }

  private static RuntimeActorReference actor() {
    var actor = mock(RuntimeActorReference.class);
    when(actor.assignmentUuid()).thenReturn(UUID.randomUUID());
    when(actor.canonicalAccountUuid()).thenReturn(UUID.randomUUID());
    when(actor.characterUuid()).thenReturn(UUID.randomUUID());
    when(actor.intentDigest()).thenReturn("c".repeat(64));
    when(actor.target()).thenReturn(PreseededActorAssignmentExpectedTarget.getDefaultInstance());
    when(actor.matchesWorldRequest(any())).thenReturn(true);
    return actor;
  }
}
