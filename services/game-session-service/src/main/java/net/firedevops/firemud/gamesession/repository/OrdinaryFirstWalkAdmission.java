package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.region.RegionRoster;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionBindingBridgeRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterSelectionService;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import org.jooq.DSLContext;

/**
 * Composes ordinary PLAY for the launched {@code playable-dev} world from its real owners. One
 * instance serves the process: its region custody shares the scheduler's live grant.
 */
final class OrdinaryFirstWalkAdmission implements AutoCloseable {
  static final String NAMESPACE = "playable-dev";
  static final long SESSION_MILLIS =
      CanonicalGameplayOriginalNewAuthenticatedSession.MAX_CANONICAL_SESSION_DURATION_MILLIS;

  /** Account's answers about the joined player. */
  record AccountSources(
      AccountPlayerAdmissionEntitlementClient entitlements,
      AccountGameplayAdmissionLeaseClient leases,
      AccountTenantCapacityClient capacity,
      AccountPublicJwksCache jwks) {}

  /** The published route, the assigned character, and its place in World. */
  record WorldSources(
      CanonicalPublishedPlayerRouteReadService routes,
      CanonicalGameplayRosterSelectionService rosters,
      CanonicalPreseededActorRuntimeReferenceClient actors,
      CanonicalInitialPlayerLocationClient placements,
      CanonicalInitialPlayerLocationRegionResolver regions) {}

  /** The owners behind World's current first-walk registration. */
  record RegistrationSources(
      OrdinaryFirstWalkCurrentness serving,
      OrdinaryFirstWalkIssuerBootstrap issuers,
      OrdinaryFirstWalkInitialAccountBarrierObservationSource initialBarriers,
      CanonicalGameplayRegionIncarnationSource incarnations) {}

  private final OrdinaryGameplayRegionCustody custody;
  private final OrdinaryGameplayAdmissionOwner admission;

  OrdinaryFirstWalkAdmission(
      String namespace,
      DSLContext dsl,
      RedisURI coordinationUri,
      RuntimeIdentity runtime,
      RegionalLeaseOwner scheduler,
      RegionRoster roster,
      Duration regionLeaseTtl,
      AccountSources account,
      WorldSources world,
      RegistrationSources registration,
      ExpiredGameplayAdmissionSettlementOwner expired,
      Clock clock) {
    if (!NAMESPACE.equals(namespace)) {
      throw new IllegalStateException("Ordinary first-walk admission runs only in playable-dev");
    }
    var redis = registration.issuers().writer();
    var tags = new CanonicalGameplayTenantGameplayTagRepository(dsl, namespace, 1);
    var regionLeases =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
                dsl,
                redis,
                coordinationUri,
                RedisScriptCatalog.fromContributions(
                    List.of(
                        new CanonicalGameplayRegionLeaseRedisScriptContribution(),
                        new CanonicalGameplayRegionBindingBridgeRedisScriptContribution())),
                registration.incarnations(),
                world.regions(),
                runtime,
                regionLeaseTtl,
                clock)
            .scheduledBy(scheduler);
    var bridge = new CanonicalGameplayRegionBindingBridgeOwner(regionLeases, world.actors(), null);
    var players =
        new OrdinaryDevCurrentJoinAccountOwner(
            account.entitlements(), registration.initialBarriers());
    var finalOwners =
        new OrdinaryDevFinalAdmissionOwners(
            dsl,
            registration.serving(),
            registration.issuers(),
            players,
            account.leases(),
            account.capacity(),
            bridge,
            tags,
            account.jwks(),
            clock);
    custody =
        new OrdinaryGameplayRegionCustody(
            regionLeases, restartTransfer(dsl, redis, tags, clock), clock);
    admission =
        new OrdinaryGameplayAdmissionOwner(
            new OrdinaryDevAdmissionPreparationOwner(
                new OrdinaryDevPreseededRosterSource(world.rosters(), world.routes()),
                world.actors(),
                world.placements(),
                world.regions(),
                registration.serving(),
                new OrdinaryDevProvisionalAdmissionOwner(
                    dsl,
                    registration.issuers(),
                    registration.serving(),
                    players,
                    account.leases(),
                    tags,
                    custody,
                    expired),
                clock),
            bridge,
            account.leases(),
            finalOwners,
            new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
                dsl, redis, tags, namespace, clock),
            clock,
            SESSION_MILLIS,
            (installation, target) -> {
              custody.admitted(installation);
              var source = installation.source;
              roster.assigned(
                  CommandRegion.newBuilder()
                      .setTenantId(source.tenantId().toString())
                      .setGameInstanceId(source.gameInstanceId().toString())
                      .setRegionId(source.regionId().toString())
                      .build(),
                  installation.status.regionEpoch());
            });
  }

  /**
   * Moves a region from an earlier Game Session process to this one under a strictly newer fence.
   * Only the empty case works here: no attested incarnation observation is composed, so a transfer
   * that still has an unfinished admission to carry over is refused.
   */
  static CanonicalGameplayRegionOwnerTransferCoordinator restartTransfer(
      DSLContext dsl,
      RedisClient redis,
      CanonicalGameplayTenantGameplayTagRepository tags,
      Clock clock) {
    var transfers = new CanonicalGameplayRegionOwnerTransferRepository(dsl, clock, tags);
    return new CanonicalGameplayRegionOwnerTransferCoordinator(
        dsl,
        clock,
        transfers,
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            dsl, redis, RedisScriptCatalog.fromContributions(List.of()), clock, tags),
        CanonicalGameplayProtectedIncarnationReceiver.forRegionOwnerTransfer(
            transfers, tags, null, null, clock));
  }

  OrdinaryGameplayAdmissionOwner admission() {
    return admission;
  }

  @Override
  public void close() {
    custody.close();
  }
}
