package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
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
  void theAssignedPlacementIsTheOnlyShapeAdmissionAccepts() {
    when(target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
    when(target.playableStateScope()).thenReturn("SHARED");
    when(target.realmId()).thenReturn(UUID.randomUUID());
    when(target.worldSlug()).thenReturn("world");
    when(target.realmSlug()).thenReturn("production");
    when(target.canonicalGameInstanceId()).thenReturn(UUID.randomUUID());
    when(target.catalogRevision()).thenReturn(1L);
    when(target.canonicalVersionId()).thenReturn(UUID.randomUUID());
    var assigned =
        PreseededActorAssignmentExpectedTarget.newBuilder()
            .setCanonicalTenantUuid(target.canonicalTenantId().toString())
            .setRealmUuid(target.realmId().toString())
            .setWorldSlug("world")
            .setRealmSlug("production")
            .setGameInstanceId(target.canonicalGameInstanceId().toString())
            .setCatalogRevision(1L)
            .setCanonicalVersionUuid(target.canonicalVersionId().toString())
            .setPlayableStateNamespaceUuid(target.playableStateNamespaceId().toString())
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .setPublishedReleaseBundleRef("release")
            .build();
    var actor = actor();
    when(actor.target()).thenReturn(assigned);
    OrdinaryGameplayAdmissionOwner.requireOrdinaryPreseededPlacement(
        target, OrdinaryDevPreseededPlacementRequest.build(target, actor));

    when(actor.target()).thenReturn(assigned.toBuilder().setCatalogRevision(2L).build());
    var stale = OrdinaryDevPreseededPlacementRequest.build(target, actor);
    assertThatThrownBy(
            () -> OrdinaryGameplayAdmissionOwner.requireOrdinaryPreseededPlacement(target, stale))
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
  void aPlayerWhoAlreadyHasAnOpenBarrierIsOnlyRead() {
    var f = new AccountFixture();
    f.current(mock(CanonicalGameplayAccountInitialOpenProof.CurrentOpen.class));
    f.owner.requireInitialOpen(f.join, f.login, f.registration);
    var order = inOrder(f.initial);
    order.verify(f.initial).loadTrust();
    order.verify(f.initial).owner(eq(f.registration), any(), any(), any(), any());
    verify(f.barrier, never()).initializeOnce(any(), any(), any(), any());
  }

  @ParameterizedTest
  @EnumSource(CanonicalGameplayAccountInitialOpenProof.Reason.class)
  void onlyAnAbsentOrPendingBarrierMayGoToItsOriginalInitializer(
      CanonicalGameplayAccountInitialOpenProof.Reason reason) {
    var f = new AccountFixture();
    f.current(refused(reason));
    var stillRefused =
        refused(CanonicalGameplayAccountInitialOpenProof.Reason.SOURCE_CONTROL_UNAVAILABLE);
    when(f.barrier.initializeOnce(any(), any(), any(), any())).thenReturn(stillRefused);
    assertThatThrownBy(() -> f.owner.requireInitialOpen(f.join, f.login, f.registration))
        .isInstanceOf(IllegalStateException.class);
    boolean starts =
        switch (reason) {
          case INITIAL_TARGET_ABSENT, TARGET_NEVER_DISPATCHED, REMOTE_OUTCOME_UNCERTAIN -> true;
          default -> false;
        };
    verify(f.barrier, org.mockito.Mockito.times(starts ? 1 : 0))
        .initializeOnce(
            f.original, f.login, target.canonicalTenantId(), target.playableStateNamespaceId());
    verifyNoInteractions(f.entitlements);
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
    when(evidence.membershipSource().gameplayAdmissionAllowed()).thenReturn(true);
    when(evidence.fields())
        .thenReturn(Map.of("gameplayAvailable", true, "allowNewGameplayBindings", true));
    var id = UUID.randomUUID();
    assertThat(f.owner.requireEntitlement(f.join, f.login, id, () -> true)).isSameAs(evidence);
    when(evidence.fields()).thenReturn(Map.of("gameplayAvailable", true));
    assertThatThrownBy(() -> f.owner.requireEntitlement(f.join, f.login, id, () -> true))
        .isInstanceOf(IllegalStateException.class);
    when(evidence.fields())
        .thenReturn(Map.of("gameplayAvailable", true, "allowNewGameplayBindings", true));
    when(evidence.isRunOwnedFixtureSource()).thenReturn(true);
    assertThatThrownBy(() -> f.owner.requireEntitlement(f.join, f.login, id, () -> true))
        .isInstanceOf(IllegalStateException.class);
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

    void current(CanonicalGameplayAccountInitialOpenProof proof) {
      when(barrier.verifyCurrentOpenForTarget(any(), any(), any())).thenReturn(proof);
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
