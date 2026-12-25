package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody.Outcome;
import net.firedevops.firemud.common.authoring.GrpcPreseededAssignmentOperationClient;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec.Result;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorResponse;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.gamesession.client.OrdinaryDevPreseededAssignmentClient;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalPublishedPlayerRoute;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OrdinaryDevAssignmentOperatorOwnerTest {
  private static final String GRANT = "sha256:" + "e".repeat(64);
  private final UUID operation = UUID.randomUUID();
  private final UUID tenant = UUID.randomUUID();
  private final UUID account = UUID.randomUUID();
  private final UUID version = UUID.randomUUID();
  private final UUID realm = UUID.randomUUID();
  private final UUID instance = UUID.randomUUID();
  private final UUID namespace = UUID.randomUUID();
  private final UUID character = UUID.randomUUID();
  private final GrpcPreseededAssignmentOperationClient custody =
      mock(GrpcPreseededAssignmentOperationClient.class);
  private final OrdinaryDevPreseededAssignmentClient entity =
      mock(OrdinaryDevPreseededAssignmentClient.class);
  private final CanonicalPlayerRouteReadService routes =
      mock(CanonicalPlayerRouteReadService.class);
  private final CanonicalPublishedPlayerRouteReadService published =
      mock(CanonicalPublishedPlayerRouteReadService.class);
  private final OrdinaryFirstWalkCurrentness world = mock(OrdinaryFirstWalkCurrentness.class);
  private final CanonicalPlayableTarget target = mock(CanonicalPlayableTarget.class);
  private final CanonicalPublishedPlayerRoute route =
      mock(CanonicalPublishedPlayerRoute.class, RETURNS_DEEP_STUBS);
  private final FirstWalkInstanceSourceCodec.Result serving =
      mock(FirstWalkInstanceSourceCodec.Result.class);
  private final OrdinaryDevAssignmentOperatorOwner owner =
      new OrdinaryDevAssignmentOperatorOwner(
          true, "playable-dev", custody, entity, routes, published, world);
  private AssignPreseededActorRequest request;
  private DevOperatorAction action;

  @BeforeEach
  void currentTarget() {
    request =
        OrdinaryDevPreseededAssignmentWire.bindIntent(
            AssignPreseededActorRequest.newBuilder()
                .setSchemaVersion(1)
                .setAssignmentUuid(UUID.randomUUID().toString())
                .setCanonicalAccountUuid(account.toString())
                .setExpectedTarget(
                    PreseededActorAssignmentExpectedTarget.newBuilder()
                        .setCanonicalTenantUuid(tenant.toString())
                        .setRealmUuid(realm.toString())
                        .setWorldSlug("world")
                        .setRealmSlug("realm")
                        .setGameInstanceId(instance.toString())
                        .setCatalogRevision(1)
                        .setCanonicalVersionUuid(version.toString())
                        .setFrozenPolicyDigest("a".repeat(64))
                        .setPlayableStateNamespaceUuid(namespace.toString())
                        .setPublishedReleaseBundleRef("release:test")
                        .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
                .setCorePayload(
                    PreseededActorAssignmentCorePayload.newBuilder()
                        .setActorKind(
                            CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                        .setDisplayName("First Walker"))
                .build());
    action =
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            operation,
            UUID.fromString(request.getAssignmentUuid()),
            UUID.randomUUID(),
            tenant,
            account,
            account,
            version,
            "sha256:" + "b".repeat(64),
            "sha256:" + request.getMutationIntentDigest());
    when(target.targetNamespace()).thenReturn("playable-dev");
    when(target.canonicalTenantId()).thenReturn(tenant);
    when(target.canonicalVersionId()).thenReturn(version);
    when(target.realmId()).thenReturn(realm);
    when(target.worldSlug()).thenReturn("world");
    when(target.realmSlug()).thenReturn("realm");
    when(target.canonicalGameInstanceId()).thenReturn(instance);
    when(target.playableStateNamespaceId()).thenReturn(namespace);
    when(target.catalogRevision()).thenReturn(1L);
    when(target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
    when(target.playableStateScope()).thenReturn("SHARED");
    when(routes.readCurrentTarget(tenant)).thenReturn(target);
    when(routes.readCurrentTarget(target)).thenReturn(target);
    when(published.readCurrent(target)).thenReturn(route);
    when(route.selectedPolicyEvidence().policyDigest()).thenReturn("sha256:" + "a".repeat(64));
    when(route.policySetEvidence().publishedReleaseBundleRef()).thenReturn("release:test");
    when(serving.identity()).thenReturn(identity());
    when(world.requireServing(target)).thenReturn(serving);
    when(entity.assign(request))
        .thenReturn(
            AssignPreseededActorResponse.newBuilder()
                .setCharacterUuid(character.toString())
                .build());
  }

  @Test
  void heldOrderIsDispatchedOnceAndOnlyItsSettledReceiptIsReturned() {
    var held = result(Outcome.HELD, null);
    var settled = result(Outcome.COMMITTED, character);
    when(custody.read(operation)).thenReturn(held, settled);
    assertThat(owner.assign(operation)).isEqualTo(settled);
    verify(entity, times(1)).assign(request);
  }

  @Test
  void settledOrderReplaysWithoutAnotherDispatchEvenAfterItsTargetMoved() {
    var settled = result(Outcome.COMMITTED, character);
    when(target.canonicalGameInstanceId()).thenReturn(UUID.randomUUID());
    when(custody.read(operation)).thenReturn(settled);
    assertThat(owner.assign(operation)).isEqualTo(settled);
    verify(entity, never()).assign(any());
  }

  @Test
  void movedTargetIsRefusedBeforeEntityIsAsked() {
    var held = result(Outcome.HELD, null);
    when(custody.read(operation)).thenReturn(held);
    when(target.canonicalGameInstanceId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(() -> owner.assign(operation)).isInstanceOf(IllegalStateException.class);
    verify(entity, never()).assign(any());
  }

  @Test
  void unsettledOrderOrChangedRegistrationIsNotSuccess() {
    var held = result(Outcome.HELD, null);
    when(custody.read(operation)).thenReturn(held);
    assertThatThrownBy(() -> owner.assign(operation)).isInstanceOf(IllegalStateException.class);

    var settled = result(Outcome.COMMITTED, character);
    when(custody.read(operation)).thenReturn(held, settled);
    var before = identity();
    var after = identity();
    when(serving.identity()).thenReturn(before, after);
    assertThatThrownBy(() -> owner.assign(operation)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void disabledOrForeignOwnerIsRefused() {
    assertThatThrownBy(() ->
            new OrdinaryDevAssignmentOperatorOwner(
                false, "playable-dev", custody, entity, routes, published, world))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            new OrdinaryDevAssignmentOperatorOwner(
                true, "prod", custody, entity, routes, published, world))
        .isInstanceOf(IllegalStateException.class);
  }

  private static Identity identity() {
    return new Identity(
        7, "sha256:" + "a".repeat(64), UUID.randomUUID(), UUID.randomUUID(), "generation");
  }

  private Result result(Outcome outcome, UUID assigned) {
    var receipt =
        assigned == null
            ? null
            : OrdinaryDevPreseededActorAssignmentReceipt.newBuilder()
                .setSchemaVersion(1)
                .setIntent(request)
                .setCharacterUuid(assigned.toString())
                .setPublishedOwnerProofDigest("c".repeat(64))
                .setAccountStagingEvidenceDigest("d".repeat(64))
                .setAccountAuthoritySnapshotDigest("f".repeat(64))
                .setMembershipAuthorityGeneration(1)
                .setOriginalGrantDigest(GRANT)
                .build();
    return new Result(
        action,
        request,
        GRANT,
        1_800_000_000_000L,
        outcome,
        receipt,
        receipt == null ? null : DevOperatorAction.sha256(receipt.toByteArray()));
  }
}
