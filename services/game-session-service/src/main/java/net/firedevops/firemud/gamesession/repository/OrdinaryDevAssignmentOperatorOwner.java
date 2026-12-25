package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.GrpcPreseededAssignmentOperationClient;
import net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec.Result;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.client.OrdinaryDevPreseededAssignmentClient;
import net.firedevops.firemud.gamesession.dto.CanonicalPublishedPlayerRoute;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Dispatches one assignment that Account already authorized, once the realm is open and World still
 * serves its exact instance. It admits nobody. Account decides whether the order is still current;
 * an order that Entity already applied can finish its settlement after it expires.
 */
public final class OrdinaryDevAssignmentOperatorOwner {
  private final GrpcPreseededAssignmentOperationClient account;
  private final OrdinaryDevPreseededAssignmentClient entity;
  private final CanonicalPlayerRouteReadService routes;
  private final CanonicalPublishedPlayerRouteReadService published;
  private final OrdinaryFirstWalkCurrentness world;

  /** The caller owns and initializes the Entity client. */
  public OrdinaryDevAssignmentOperatorOwner(
      boolean enabled,
      String namespace,
      GrpcPreseededAssignmentOperationClient account,
      OrdinaryDevPreseededAssignmentClient entity,
      CanonicalPlayerRouteReadService routes,
      CanonicalPublishedPlayerRouteReadService published,
      OrdinaryFirstWalkCurrentness world) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) throw unavailable();
    this.account = Objects.requireNonNull(account);
    this.entity = Objects.requireNonNull(entity);
    this.routes = Objects.requireNonNull(routes);
    this.published = Objects.requireNonNull(published);
    this.world = Objects.requireNonNull(world);
  }

  Result assign(UUID operation) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
    var before = account.read(operation);
    // A settled receipt is final, so later changes to the realm or its instance don't matter.
    if (before.outcome() == DevOperatorCustody.Outcome.COMMITTED) return before;
    if (before.outcome() != DevOperatorCustody.Outcome.HELD) throw unavailable();
    var source = source(before);
    var assigned = entity.assign(before.request());
    var settled = account.read(operation);
    if (settled.outcome() != DevOperatorCustody.Outcome.COMMITTED
        || !before.action().equals(settled.action())
        || !before.request().equals(settled.request())
        || !before.grantDigest().equals(settled.grantDigest())
        || before.validBeforeEpochMillis() != settled.validBeforeEpochMillis()
        || !assigned.getCharacterUuid().equals(settled.receipt().getCharacterUuid())
        || !source.equals(source(settled))) throw unavailable();
    return settled;
  }

  private record Current(CanonicalPublishedPlayerRoute published, Identity registration) {}

  private Current source(Result operation) {
    var request = operation.request();
    var expected = request.getExpectedTarget();
    var target = routes.readCurrentTarget(operation.action().tenantId());
    if (!DevOperatorAction.NAMESPACE.equals(target.targetNamespace())
        || !expected.getCanonicalTenantUuid().equals(target.canonicalTenantId().toString())
        || !expected.getCanonicalVersionUuid().equals(target.canonicalVersionId().toString())
        || !expected.getRealmUuid().equals(target.realmId().toString())
        || !expected.getWorldSlug().equals(target.worldSlug())
        || !expected.getRealmSlug().equals(target.realmSlug())
        || !expected.getGameInstanceId().equals(target.canonicalGameInstanceId().toString())
        || !expected
            .getPlayableStateNamespaceUuid()
            .equals(target.playableStateNamespaceId().toString())
        || expected.getCatalogRevision() != target.catalogRevision()
        || !"PRESEEDED_ONLY".equals(target.characterCreationPolicy())
        || !"SHARED".equals(target.playableStateScope())) throw unavailable();
    var policy = published.readCurrent(target);
    if (!("sha256:" + expected.getFrozenPolicyDigest())
            .equals(policy.selectedPolicyEvidence().policyDigest())
        || !expected
            .getPublishedReleaseBundleRef()
            .equals(policy.policySetEvidence().publishedReleaseBundleRef())) {
      throw unavailable();
    }
    var registration = world.requireServing(target);
    if (!target.equals(routes.readCurrentTarget(target))
        || !policy.equals(published.readCurrent(target))) throw unavailable();
    return new Current(policy, registration.identity());
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact ordinary assignment operation unavailable");
  }
}
