package net.firedevops.firemud.entitymanagement.items;

import java.time.Instant;
import java.util.UUID;
import net.firedevops.firemud.common.account.RuntimeAccountIdentityEvidence;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentOwnerEvidence;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentRequest;
import net.firedevops.firemud.entitymanagement.service.PreseededActorCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;

/** Real assignments and runtime projections, with controlled Account and publication evidence. */
final class ItemPlayers {
  private ItemPlayers() {}

  static PlayerExecutionContext assign(
      CharacterRepository characters,
      UUID tenant,
      UUID instance,
      UUID version,
      UUID realm,
      UUID namespace,
      int number) {
    var order = UUID.randomUUID();
    var account = UUID.randomUUID();
    var scope = PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
    var name =
        switch (number) {
          case 1 -> "Ash";
          case 2 -> "Bryn";
          default -> "Player " + number;
        };
    var request =
        new PreseededActorAssignmentRequest(
            order,
            account,
            new PreseededActorCorePayload(PreseededActorCorePayload.ActorKind.PLAYER, name),
            new PreseededActorAssignmentExpectedTarget(
                tenant,
                realm,
                "world",
                "realm",
                instance.toString(),
                1L,
                version,
                "2".repeat(64),
                namespace,
                "release-bundle/test",
                scope));
    var evidence =
        new PreseededActorAssignmentOwnerEvidence(
            order,
            account,
            PreseededActorAssignmentOwnerEvidence.Eligibility.ELIGIBLE,
            Instant.now(),
            1L,
            "1".repeat(64),
            tenant,
            realm,
            "world",
            "realm",
            instance.toString(),
            1L,
            version,
            "2".repeat(64),
            namespace,
            scope,
            PreseededActorAssignmentOwnerEvidence.PublishedEntryPolicy.PRESEEDED_ONLY,
            PreseededActorAssignmentOwnerEvidence.AccountPurpose.PRESEEDED_ACTOR_STAGING,
            PreseededActorAssignmentOwnerEvidence.AccountCurrentness.CURRENT_AT_REVALIDATION,
            "3".repeat(64),
            "4".repeat(64),
            "release-bundle/test");
    var grant =
        new DevOperatorGrant(
            new DevOperatorAction(
                DevOperatorAction.Kind.ASSIGN_PRESEEDED,
                UUID.randomUUID(),
                order,
                UUID.randomUUID(),
                tenant,
                account,
                account,
                version,
                "sha256:" + "a".repeat(64),
                "sha256:" + request.mutationIntentDigest()),
            UUID.randomUUID(),
            "sha256:" + "b".repeat(64),
            System.currentTimeMillis() + 60000L);
    var result =
        characters.assignOrdinaryDevPreseededActor(
            request,
            evidence,
            new RuntimeAccountIdentityEvidence(
                1, "playable-dev", order, account, number, "ACCOUNT_DATABASE_INSERT"),
            request.mutationIntentDigest(),
            grant);
    return PlayerExecutionContext.newBuilder()
        .setTenantId(tenant.toString())
        .setGameInstanceId(instance.toString())
        .setAccountId(account.toString())
        .setRealmId(realm.toString())
        .setPlayableStateNamespaceId(namespace.toString())
        .setPlayableStateScope("SHARED")
        .setSessionId(UUID.randomUUID().toString())
        .setCharacterId(result.characterUuid().toString())
        .build();
  }
}
