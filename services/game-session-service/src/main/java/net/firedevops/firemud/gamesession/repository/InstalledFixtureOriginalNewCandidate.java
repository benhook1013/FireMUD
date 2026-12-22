package net.firedevops.firemud.gamesession.repository;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.State;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Candidate;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBindingLocalRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewCandidateRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/** Advances one exact installed fixture attempt through the existing provisional owners. */
public final class InstalledFixtureOriginalNewCandidate {
  private final DSLContext sql;
  private final RunOwnedIssuerBootstrap issuers;
  private final AccountGameplayAdmissionLeaseClient leases;
  private final PinnedRedisClient redis;
  private final CanonicalGameplayBindingInventoryRepository inventory;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final RedisScriptCatalog issuerScripts =
      RedisScriptCatalog.fromContributions(
          List.of(new CanonicalGameplayIssuerBindingLocalRedisScriptContribution()));
  private final RedisScriptCatalog candidateScripts =
      RedisScriptCatalog.fromContributions(
          List.of(new CanonicalGameplayOriginalNewCandidateRedisScriptContribution()));

  public InstalledFixtureOriginalNewCandidate(
      DSLContext sql,
      RunOwnedIssuerBootstrap issuers,
      AccountGameplayAdmissionLeaseClient leases,
      PinnedRedisClient redis) {
    this.sql = Objects.requireNonNull(sql);
    this.issuers = Objects.requireNonNull(issuers);
    this.leases = Objects.requireNonNull(leases);
    this.redis = Objects.requireNonNull(redis);
    inventory = new CanonicalGameplayBindingInventoryRepository(sql);
    tags = new CanonicalGameplayTenantGameplayTagRepository(sql, "dev", 1);
  }

  public CanonicalGameplayAdmissionDecision install(
      Attempt attempt,
      CanonicalGameplayLoginResult login,
      CanonicalPlayableTarget target,
      CanonicalInitialPlayerLocationRequest placement,
      ResolvedRegion region) {
    var selected = placement.getExpectedTarget();
    if (!"dev".equals(target.targetNamespace())
        || !region.runOwnedFixture()
        || placement.getSchemaVersion() != 3
        || !selected.equals(region.observation().getExpectedTarget())
        || !selected.hasFixturePolicySeal()
        || !target.canonicalTenantId().toString().equals(selected.getCanonicalTenantUuid())
        || !target.canonicalGameInstanceId().toString().equals(selected.getGameInstanceId())
        || !target
            .playableStateNamespaceId()
            .toString()
            .equals(selected.getPlayableStateNamespaceUuid())
        || !login.evidence().accountId().toString().equals(placement.getCanonicalAccountUuid())) {
      throw unavailable();
    }
    var prepared =
        issuers.withCurrentIssuer((writer, current) -> {
          var issuer = current.readFreshCurrentState();
          var anchor =
              sql.transactionResult(configuration -> {
                var transaction = DSL.using(configuration);
                CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(transaction);
                return CanonicalGameplayIssuerBootstrapCoverageRepository
                    .readInstalledAnchorForBindingPreparationInTransaction(transaction, issuer);
              });
          var identity =
              new CanonicalGameplayBindingIdentity(
                  login.evidence().accountId(),
                  target.canonicalTenantId(),
                  target.playableStateNamespaceId(),
                  UUID.fromString(placement.getCharacterUuid()),
                  target.playableStateScope(),
                  target.canonicalGameInstanceId(),
                  target.gameInstanceId(),
                  attempt.sessionId().toString(),
                  region.operationalRegionId(),
                  expectedRegionEpoch(region),
                  anchor.issuerId(),
                  anchor.issuerAuthGeneration(),
                  anchor.layoutVersion(),
                  anchor.partitionCount(),
                  anchor.partitionCapacity());
          var operation =
              new CanonicalGameplayIssuerBindingLocalOperationRepository(sql, current)
                  .beginOrResumeOrdinaryNew(
                      new CanonicalGameplayIssuerBindingLocalOperation.Request(
                          attempt.requestId(), attempt.transitionId(), identity, null, null));
          var projection =
              new CanonicalGameplayIssuerBindingLocalProjectionRepository(sql, current);
          new CanonicalGameplayIssuerBindingLocalRedisOwner(
                  writer, issuerScripts, projection, current)
              .projectAndRead(operation);
          return operation.preparedTransition();
        });
    var identity = prepared.candidate();
    var generation = prepared.bindingGeneration();
    byte[] credential = login.compactJwtBytes();
    try {
      var lease =
          leases.acquire(
              attempt.requestId(),
              new String(credential, StandardCharsets.US_ASCII),
              accountCandidate(identity),
              target.admissionDecisionTarget(),
              generation);
      if (lease.state() != State.PENDING) throw unavailable();
      var decision =
          new CanonicalGameplayAdmissionDecision(
              attempt.transitionId(),
              lease.originalLeaseEvidence(),
              identity,
              generation,
              null,
              target);
      new CanonicalGameplayOriginalNewCandidateRedisOwner(redis, candidateScripts, inventory, tags)
          .installOnce(decision);
      return decision;
    } finally {
      Arrays.fill(credential, (byte) 0);
    }
  }

  private BigInteger expectedRegionEpoch(ResolvedRegion region) {
    var current = region.lifecycleAssignment();
    var request = current.request();
    var source =
        new CanonicalGameplayRegionRuntimeStatusRepository.Source(
            request.canonicalTenantId(),
            request.canonicalGameInstanceId(),
            current.canonicalRegionId(),
            current.operationalRegionId(),
            current.lifecycleEpoch(),
            current.lifecycleRowVersion(),
            request,
            null,
            null,
            current.preparationInputDigest(),
            CanonicalGameplayRegionRuntimeStatusRepository.RUN_OWNED_FIXTURE_SOURCE_KIND);
    return new CanonicalGameplayRegionRuntimeStatusRepository(sql)
        .find(source)
        .map(status -> {
          if (status.paused()) throw unavailable();
          return BigInteger.valueOf(status.regionEpoch());
        })
        .orElse(BigInteger.ONE);
  }

  private static Candidate accountCandidate(CanonicalGameplayBindingIdentity binding) {
    return new Candidate(
        binding.accountId(),
        binding.tenantId(),
        binding.playableStateNamespaceId(),
        binding.characterId(),
        binding.playableStateScope(),
        binding.gameInstanceId(),
        binding.runtimeGameInstanceId(),
        UUID.fromString(binding.sessionId()),
        binding.regionId(),
        binding.regionEpoch(),
        binding.issuerId(),
        binding.issuerAuthGeneration(),
        binding.issuerIndexLayoutVersion(),
        binding.issuerIndexPartitionCount(),
        binding.issuerIndexPartitionCapacity());
  }

  public record Attempt(UUID requestId, UUID transitionId, UUID sessionId) {
    public static Attempt create() {
      return new Attempt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Installed original NEW candidate is unavailable");
  }
}
