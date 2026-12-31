package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.State;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Candidate;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountMemberRepairRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBindingLocalRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewCandidateRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/** Takes one placed character through the existing issuer, lease, candidate and region owners. */
final class OrdinaryDevProvisionalAdmissionOwner {
  private final DSLContext sql;
  private final PinnedRedisClient redis;
  private final OrdinaryFirstWalkIssuerBootstrap issuers;
  private final OrdinaryFirstWalkCurrentness firstWalk;
  private final OrdinaryDevCurrentJoinAccountOwner account;
  private final AccountGameplayAdmissionLeaseClient leases;
  private final OrdinaryGameplayRegionCustody regions;
  private final ExpiredGameplayAdmissionSettlementOwner expired;
  private final CanonicalGameplayBindingInventoryRepository inventory;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final RedisScriptCatalog issuerScripts =
      RedisScriptCatalog.fromContributions(
          List.of(new CanonicalGameplayIssuerBindingLocalRedisScriptContribution()));
  private final RedisScriptCatalog candidateScripts =
      RedisScriptCatalog.fromContributions(
          List.of(new CanonicalGameplayOriginalNewCandidateRedisScriptContribution()));
  private final RedisScriptCatalog accountMemberScripts =
      RedisScriptCatalog.fromContributions(
          List.of(new CanonicalGameplayAccountMemberRepairRedisScriptContribution()));

  OrdinaryDevProvisionalAdmissionOwner(
      DSLContext sql,
      OrdinaryFirstWalkIssuerBootstrap issuers,
      OrdinaryFirstWalkCurrentness firstWalk,
      OrdinaryDevCurrentJoinAccountOwner account,
      AccountGameplayAdmissionLeaseClient leases,
      CanonicalGameplayTenantGameplayTagRepository tags,
      OrdinaryGameplayRegionCustody regions,
      ExpiredGameplayAdmissionSettlementOwner expired) {
    this.sql = Objects.requireNonNull(sql);
    this.issuers = Objects.requireNonNull(issuers);
    this.redis = issuers.writer();
    this.firstWalk = Objects.requireNonNull(firstWalk);
    this.account = Objects.requireNonNull(account);
    this.leases = Objects.requireNonNull(leases);
    this.regions = Objects.requireNonNull(regions);
    this.expired = Objects.requireNonNull(expired);
    inventory = new CanonicalGameplayBindingInventoryRepository(sql);
    this.tags = Objects.requireNonNull(tags);
  }

  OrdinaryGameplayAdmissionOwner.PreparedOriginal prepare(
      OrdinaryGameplayAdmissionOwner.Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current,
      CanonicalInitialPlayerLocationRequest placement,
      ResolvedRegion region,
      Identity registration,
      Deadline deadline) {
    var target = join.scope().publicTarget();
    var selected = placement.getExpectedTarget();
    requireCurrent(join, login, current, target, registration, deadline);
    if (region.runOwnedFixture()
        || placement.getSchemaVersion() != 1
        || selected.hasFixturePolicySeal()
        || !placement.getExpectedTarget().equals(region.observation().getExpectedTarget())
        || !target.canonicalTenantId().toString().equals(selected.getCanonicalTenantUuid())
        || !target.canonicalGameInstanceId().toString().equals(selected.getGameInstanceId())
        || !target
            .playableStateNamespaceId()
            .toString()
            .equals(selected.getPlayableStateNamespaceUuid())
        || !login.evidence().accountId().toString().equals(placement.getCanonicalAccountUuid())) {
      throw unavailable();
    }
    var assignment = region.lifecycleAssignment();
    var source =
        new CanonicalGameplayRegionRuntimeStatusRepository.Source(
            target.canonicalTenantId(),
            target.canonicalGameInstanceId(),
            assignment.canonicalRegionId(),
            assignment.operationalRegionId(),
            assignment.lifecycleEpoch(),
            assignment.lifecycleRowVersion(),
            assignment.request(),
            assignment.captureId(),
            assignment.graphSha256(),
            assignment.preparationInputDigest());
    attempt.inTurn(deadline, () -> account.requireInitialOpen(join, login, registration, deadline));
    requireCurrent(join, login, current, target, registration, deadline);
    var epoch = regionEpoch(source, deadline);
    requireCurrent(join, login, current, target, registration, deadline);

    var issuer = issuers.currentSource(registration);
    var issuerState = issuer.readFreshCurrentState();
    var anchor =
        sql.transactionResult(configuration -> {
          var tx = DSL.using(configuration);
          // Another writer may hold the inventory clock. Waiting for it ends with this PLAY.
          tx.fetch(
              "SELECT set_config('statement_timeout', ?, true)",
              Math.max(1L, deadline.timeRemaining(TimeUnit.MILLISECONDS)) + "ms");
          CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
          return CanonicalGameplayIssuerBootstrapCoverageRepository
              .readInstalledAnchorForBindingPreparationInTransaction(tx, issuerState);
        });
    if (!BigInteger.ONE.equals(anchor.layoutVersion())
        || !BigInteger.ONE.equals(anchor.partitionCount())
        || !BigInteger.valueOf(128).equals(anchor.partitionCapacity())) throw unavailable();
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
            epoch,
            anchor.issuerId(),
            anchor.issuerAuthGeneration(),
            anchor.layoutVersion(),
            anchor.partitionCount(),
            anchor.partitionCapacity());
    // An earlier attempt may have lost its connection or process before FINAL. Its owners end it
    // here once it expired; anything still open keeps fencing this character below.
    expired.settleExpired(
        identity.tenantId(), identity.playableStateNamespaceId(), identity.characterId());
    requireCurrent(join, login, current, target, registration, deadline);
    var localOwner = new CanonicalGameplayIssuerBindingLocalOperationRepository(sql, issuer);
    // Players enter and leave the same issuer partition together, so each step waits its turn.
    var operation =
        CanonicalGameplayIssuerPartitionBusyException.whileBusy(
            deadline,
            () ->
                localOwner.beginOrResumeOrdinaryNew(
                    new CanonicalGameplayIssuerBindingLocalOperation.Request(
                        attempt.requestId(), attempt.transitionId(), identity, null, null)));
    var projection = new CanonicalGameplayIssuerBindingLocalProjectionRepository(sql, issuer);
    var localRedis =
        new CanonicalGameplayIssuerBindingLocalRedisOwner(redis, issuerScripts, projection, issuer);
    CanonicalGameplayIssuerPartitionBusyException.whileBusy(
        deadline, () -> localRedis.projectAndRead(operation));
    var prepared = operation.preparedTransition();
    if (!identity.equals(prepared.candidate())) throw unavailable();
    attempt.keepTurn(deadline);
    requireCurrent(join, login, current, target, registration, deadline);

    byte[] credential = login.compactJwtBytes();
    CanonicalGameplayAdmissionDecision decision;
    try {
      var lease =
          leases.acquire(
              attempt.requestId(),
              new String(credential, StandardCharsets.US_ASCII),
              accountCandidate(identity),
              target.admissionDecisionTarget(),
              prepared.bindingGeneration());
      if (lease.state() != State.PENDING) throw unavailable();
      decision =
          new CanonicalGameplayAdmissionDecision(
              attempt.transitionId(),
              lease.originalLeaseEvidence(),
              identity,
              prepared.bindingGeneration(),
              null,
              target);
      if (!attempt.requestId().equals(decision.requestId())) throw unavailable();
    } finally {
      Arrays.fill(credential, (byte) 0);
    }
    requireCurrent(join, login, current, target, registration, deadline);
    new CanonicalGameplayOriginalNewCandidateRedisOwner(redis, candidateScripts, inventory, tags)
        .installOnce(decision);
    CanonicalGameplayCapacityEvidenceBudget.establishFirstWalk(sql, identity.tenantId());
    requireCurrent(join, login, current, target, registration, deadline);
    new CanonicalGameplayAccountMemberRepairOwner(sql, redis, accountMemberScripts)
        .repair(decision.bindingDecisionId());
    var acknowledgements =
        new CanonicalGameplayIssuerBindingLocalAcknowledgementRepository(sql, issuer);
    CanonicalGameplayIssuerPartitionBusyException.whileBusy(
        deadline,
        () -> {
          var progressed = localOwner.beginOrResumeOrdinaryNew(operation.request());
          return acknowledgements.acknowledge(localRedis.projectAndRead(progressed));
        });
    requireCurrent(join, login, current, target, registration, deadline);
    // The scheduler may still be settling the region after a restart. Neither the Account
    // lease nor the current login and JOIN budget can be extended by that wait.
    var installation =
        regions.installForPlay(
            identity,
            attempt.transitionId(),
            placement,
            decision.leaseExpiresAtEpochMillis().longValueExact(),
            deadline);
    if (!source.equals(installation.source)
        || installation.status.regionEpoch() != epoch.longValueExact()) throw unavailable();
    requireCurrent(join, login, current, target, registration, deadline);
    return new OrdinaryGameplayAdmissionOwner.PreparedOriginal(
        decision,
        placement,
        installation,
        region.observation().getObservedRuntimeRoomKey(),
        () -> capacityRequest(attempt, join, login, current, decision));
  }

  boolean excludesAdmission(UUID transitionId) {
    return expired.excludesAdmission(transitionId);
  }

  /** An unknown region starts at 1. The region owner checks the epoch again when it installs. */
  private BigInteger regionEpoch(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source, Deadline deadline) {
    return new CanonicalGameplayRegionRuntimeStatusRepository(sql)
        .find(source)
        .map(status -> {
          if (status.paused()) throw unavailable();
          // A restart may still be acquiring and settling the grant. Wait before preparing a
          // candidate, so an unavailable grant cannot fence a later PLAY until lease expiry.
          regions.awaitRestart(source, status.regionEpoch(), deadline);
          return BigInteger.valueOf(status.regionEpoch());
        })
        .orElse(BigInteger.ONE);
  }

  private TenantCapacityAdmission.Request capacityRequest(
      OrdinaryGameplayAdmissionOwner.Attempt attempt,
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current,
      CanonicalGameplayAdmissionDecision decision) {
    var entitlement = account.requireEntitlement(join, login, attempt.requestId(), current);
    var identity = decision.candidate();
    var target = decision.targetEvidence();
    var context =
        new TenantCapacityAdmission.PlayerContext(
            identity.accountId(),
            identity.tenantId(),
            identity.playableStateNamespaceId(),
            identity.gameInstanceId(),
            identity.characterId(),
            attempt.sessionId(),
            target.realmId(),
            attempt.requestId(),
            "SHARED");
    var offered =
        new TenantCapacityAdmission.Request(
                new TenantCapacityAdmission.Identity(
                    identity.tenantId(), attempt.requestId(), attempt.transitionId()),
                attempt.capacityAttemptId(),
                1,
                target.targetNamespace(),
                context,
                TenantCapacityAdmission.Operation.CAPACITY_CREATING,
                new TenantCapacityAdmission.Shape(0, 0, 0),
                new TenantCapacityAdmission.Shape(1, 0, 0),
                TenantCapacityAdmission.Evidence.player(entitlement),
                1L,
                null)
            .withDigest();
    OriginalNewCapacityExecution.requireOriginalNewRequest(offered);
    if (!Objects.equals(
        offered.evidence().fields().get("authorityTuple"),
        decision.leaseEvidence().carrier().get("authorityTuple"))) throw unavailable();
    return offered;
  }

  private void requireCurrent(
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      BooleanSupplier current,
      CanonicalPlayableTarget target,
      Identity expected,
      Deadline deadline) {
    if (deadline.isExpired()
        || !current.getAsBoolean()
        || !join.scope().evidence().equals(login.evidence())
        || !expected.equals(firstWalk.requireServing(target, deadline).identity())
        || !current.getAsBoolean()) throw unavailable();
  }

  private static Candidate accountCandidate(CanonicalGameplayBindingIdentity identity) {
    return new Candidate(
        identity.accountId(),
        identity.tenantId(),
        identity.playableStateNamespaceId(),
        identity.characterId(),
        identity.playableStateScope(),
        identity.gameInstanceId(),
        identity.runtimeGameInstanceId(),
        UUID.fromString(identity.sessionId()),
        identity.regionId(),
        identity.regionEpoch(),
        identity.issuerId(),
        identity.issuerAuthGeneration(),
        identity.issuerIndexLayoutVersion(),
        identity.issuerIndexPartitionCount(),
        identity.issuerIndexPartitionCapacity());
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact ordinary first-walk provisional admission unavailable");
  }
}
