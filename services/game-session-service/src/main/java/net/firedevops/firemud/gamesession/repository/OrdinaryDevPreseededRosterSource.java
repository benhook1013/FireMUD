package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRosterClient;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRosterClient.VerifiedPreseededAssignment;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterSelectionService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;

/** Finds the character that Entity has assigned to the joined player. */
final class OrdinaryDevPreseededRosterSource {
  private final CanonicalGameplayRosterSelectionService roster;
  private final CanonicalPublishedPlayerRouteReadService published;

  OrdinaryDevPreseededRosterSource(
      CanonicalGameplayRosterSelectionService roster,
      CanonicalPublishedPlayerRouteReadService published) {
    this.roster = Objects.requireNonNull(roster);
    this.published = Objects.requireNonNull(published);
  }

  VerifiedPreseededAssignment read(
      OrdinaryGameplayAdmissionOwner.Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current) {
    var target = join.scope().publicTarget();
    if (!current.getAsBoolean()
        || !"PRESEEDED_ONLY".equals(target.characterCreationPolicy())
        || !"SHARED".equals(target.playableStateScope())) throw unavailable();
    var before = published.readCurrent(target);
    if (!target.equals(before.route())) throw unavailable();
    var context =
        PlayerExecutionContext.newBuilder()
            .setRequestId(attempt.requestId().toString())
            .setAccountId(login.evidence().accountId().toString())
            // The roster message calls this a session. Before admission it is the LOGIN's caller.
            .setSessionId(join.scope().original().callerContextId().toString())
            .setTenantId(target.canonicalTenantId().toString())
            .setRealmId(target.realmId().toString())
            .setPlayableStateNamespaceId(target.playableStateNamespaceId().toString())
            .setPlayableStateScope(target.playableStateScope())
            .setGameInstanceId(target.canonicalGameInstanceId().toString())
            .build();
    if (!(roster.select(context, null, null)
            instanceof CanonicalGameplayRosterSelectionService.SelectedOwnerReference selected)
        || !CanonicalGameplayRosterClient.expectedTarget(before)
            .equals(selected.ownerReference().target())
        || !login.evidence().accountId().equals(selected.ownerReference().canonicalAccountUuid())
        || !before.equals(published.readCurrent(target))
        || !current.getAsBoolean()) throw unavailable();
    return selected.ownerReference();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("No assigned character is available for this player");
  }
}
