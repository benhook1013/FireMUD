package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewOriginFinalAdmissionRedisScriptContribution;
import org.jooq.DSLContext;

/**
 * FINAL's existing owners for the current first-walk registration. The target is known only at
 * JOIN, so they are composed for each use and keep no answer between uses.
 */
final class OrdinaryDevFinalAdmissionOwners implements OrdinaryGameplayAdmissionOwner.FinalOwners {
  private static final long COMPOSITION_SECONDS = 5;

  private final DSLContext sql;
  private final PinnedRedisClient redis;
  private final OrdinaryFirstWalkCurrentness firstWalk;
  private final OrdinaryFirstWalkIssuerBootstrap issuers;
  private final OrdinaryDevCurrentJoinAccountOwner account;
  private final AccountGameplayAdmissionLeaseClient leases;
  private final AccountTenantCapacityClient capacity;
  private final CanonicalGameplayRegionBindingBridgeOwner bridge;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final CanonicalGameplayOriginalNewBoundCredentialVerifier credentials;
  private final Clock clock;
  private final RedisScriptCatalog scripts =
      RedisScriptCatalog.fromContributions(
          List.of(
              new CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution(),
              new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution(),
              new CanonicalGameplayOriginalNewOriginFinalAdmissionRedisScriptContribution()));

  OrdinaryDevFinalAdmissionOwners(
      DSLContext sql,
      OrdinaryFirstWalkCurrentness firstWalk,
      OrdinaryFirstWalkIssuerBootstrap issuers,
      OrdinaryDevCurrentJoinAccountOwner account,
      AccountGameplayAdmissionLeaseClient leases,
      AccountTenantCapacityClient capacity,
      CanonicalGameplayRegionBindingBridgeOwner bridge,
      CanonicalGameplayTenantGameplayTagRepository tags,
      AccountPublicJwksCache jwks,
      Clock clock) {
    this.sql = Objects.requireNonNull(sql);
    this.firstWalk = Objects.requireNonNull(firstWalk);
    this.issuers = Objects.requireNonNull(issuers);
    this.redis = issuers.writer();
    this.account = Objects.requireNonNull(account);
    this.leases = Objects.requireNonNull(leases);
    this.capacity = Objects.requireNonNull(capacity);
    this.bridge = Objects.requireNonNull(bridge);
    this.tags = Objects.requireNonNull(tags);
    this.clock = Objects.requireNonNull(clock);
    this.credentials =
        new CanonicalGameplayOriginalNewBoundCredentialVerifier(
            Objects.requireNonNull(jwks), clock);
  }

  @Override
  public CanonicalGameplayOriginalNewFinalAdmissionCoordinator finalAdmission(
      CanonicalPlayableTarget target) {
    var deadline = Deadline.after(COMPOSITION_SECONDS, TimeUnit.SECONDS);
    var registration = firstWalk.requireServing(target, deadline).identity();
    return new CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
        new CanonicalGameplayBindingInventoryRepository(sql),
        leases,
        account.owner(target, registration, deadline),
        issuerBarrier(registration),
        bridge,
        credentials,
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(redis, scripts, clock, tags),
        clock,
        capacity,
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(sql, redis, scripts, clock, tags));
  }

  @Override
  public CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuerBarrier(
      CanonicalPlayableTarget target) {
    return issuerBarrier(
        firstWalk
            .requireServing(target, Deadline.after(COMPOSITION_SECONDS, TimeUnit.SECONDS))
            .identity());
  }

  private CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuerBarrier(Identity registration) {
    var issuer = issuers.currentSource(registration);
    return new CanonicalGameplayIssuerAdmissionBarrierRedisOwner(
        redis,
        scripts,
        new CanonicalGameplayIssuerAdmissionBarrierRepository(sql, tags, issuer),
        issuer);
  }
}
