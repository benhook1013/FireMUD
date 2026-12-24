package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.State;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Candidate;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountMemberRepairRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBindingLocalRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewCandidateRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Advances one exact installed fixture attempt through the existing provisional owners. */
public final class InstalledFixtureOriginalNewCandidate {
  private static final Logger LOG =
      LoggerFactory.getLogger(InstalledFixtureOriginalNewCandidate.class);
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
  private final RedisScriptCatalog accountMemberScripts =
      RedisScriptCatalog.fromContributions(
          List.of(new CanonicalGameplayAccountMemberRepairRedisScriptContribution()));

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "The installation owns the SQL and Redis clients and shares them with this owner.")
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
    synchronized (attempt.lock) {
      return installCurrent(attempt, login, target, placement, region);
    }
  }

  private CanonicalGameplayAdmissionDecision installCurrent(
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
    attempt.requireOriginalScope(target, placement);
    if (attempt.prepared != null) {
      if (!placement.equals(attempt.preparedPlacement)
          || !target.equals(attempt.prepared.targetEvidence())
          || !region.operationalRegionId().equals(attempt.prepared.candidate().regionId())) {
        throw unavailable();
      }
      return attempt.prepared;
    }
    var operation =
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
          var localOperation =
              new CanonicalGameplayIssuerBindingLocalOperationRepository(sql, current)
                  .beginOrResumeOrdinaryNew(
                      new CanonicalGameplayIssuerBindingLocalOperation.Request(
                          attempt.requestId(), attempt.transitionId(), identity, null, null));
          LOG.info("Installed fixture original NEW issuer registration verified");
          var projection =
              new CanonicalGameplayIssuerBindingLocalProjectionRepository(sql, current);
          new CanonicalGameplayIssuerBindingLocalRedisOwner(
                  writer, issuerScripts, projection, current)
              .projectAndRead(localOperation);
          return localOperation;
        });
    var prepared = operation.preparedTransition();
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
      long leaseReceived = System.nanoTime();
      LOG.info("Installed fixture original NEW lease received");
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
      new CanonicalGameplayAccountMemberRepairOwner(sql, redis, accountMemberScripts)
          .repair(decision.bindingDecisionId());
      LOG.info(
          "Installed fixture original NEW account index verified elapsed_ms={}",
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - leaseReceived));
      issuers.withCurrentIssuer((writer, current) -> {
        var progressed =
            new CanonicalGameplayIssuerBindingLocalOperationRepository(sql, current)
                .beginOrResumeOrdinaryNew(operation.request());
        var projection = new CanonicalGameplayIssuerBindingLocalProjectionRepository(sql, current);
        var actual =
            new CanonicalGameplayIssuerBindingLocalRedisOwner(
                    writer, issuerScripts, projection, current)
                .projectAndRead(progressed);
        return new CanonicalGameplayIssuerBindingLocalAcknowledgementRepository(sql, current)
            .acknowledge(actual);
      });
      attempt.preparedPlacement = placement;
      attempt.prepared = decision;
      LOG.info(
          "Installed fixture original NEW provisional candidate verified elapsed_ms={}",
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - leaseReceived));
      return attempt.prepared;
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

  public static final class Attempt {
    private final Object lock = new Object();
    private final UUID requestId = UUID.randomUUID();
    private final UUID transitionId = UUID.randomUUID();
    private final UUID sessionId = UUID.randomUUID();
    private final UUID capacityAttemptId = UUID.randomUUID();
    private TenantCapacityAdmission.Request capacity;
    private CanonicalPlayableTarget originalTarget;
    private CanonicalInitialPlayerLocationRequest originalPlacement;

    private CanonicalGameplayRegionLeaseOwner.Installation installation;
    private boolean regionBridgeCompleted;
    private CanonicalGameplayAdmissionDecision prepared;
    private CanonicalInitialPlayerLocationRequest preparedPlacement;

    private Attempt() {}

    /** Runs one step of this attempt alone; final admission finishes the attempt under it too. */
    <T> T exclusively(Supplier<T> step) {
      synchronized (lock) {
        return step.get();
      }
    }

    CanonicalGameplayRegionLeaseOwner.Installation regionInstallation(
        Supplier<CanonicalGameplayRegionLeaseOwner.Installation> acquire) {
      synchronized (lock) {
        if (installation == null) installation = Objects.requireNonNull(acquire.get());
        return installation;
      }
    }

    void requirePrepared(
        CanonicalGameplayAdmissionDecision decision,
        CanonicalInitialPlayerLocationRequest placement) {
      synchronized (lock) {
        if (prepared == null || prepared != decision || !preparedPlacement.equals(placement)) {
          throw unavailable();
        }
      }
    }

    /** Retain a successful bridge only for this attempt's exact private installation. */
    void bridgeRegionInstallation(
        CanonicalGameplayRegionLeaseOwner.Installation expected, Runnable bridge) {
      synchronized (lock) {
        if (expected == null || installation != expected) throw unavailable();
        if (!regionBridgeCompleted) {
          bridge.run();
          regionBridgeCompleted = true;
        }
      }
    }

    public static Attempt create() {
      return new Attempt();
    }

    /**
     * Pins the original PLAY before its first owner request. Even an unavailable reply might have
     * left effects, so a changed selection cannot replace or reuse these request identities.
     */
    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "The placement request is an immutable value kept only for comparison.")
    public void requireOriginalScope(
        CanonicalPlayableTarget target, CanonicalInitialPlayerLocationRequest placement) {
      Objects.requireNonNull(target);
      Objects.requireNonNull(placement);
      synchronized (lock) {
        if (originalTarget == null) {
          originalTarget = target;
          originalPlacement = placement;
        } else if (!originalTarget.equals(target) || !originalPlacement.equals(placement)) {
          throw unavailable();
        }
      }
    }

    public boolean matchesOriginalTarget(CanonicalPlayableTarget target) {
      synchronized (lock) {
        return originalTarget == null || originalTarget.equals(target);
      }
    }

    public UUID requestId() {
      return requestId;
    }

    UUID transitionId() {
      return transitionId;
    }

    UUID sessionId() {
      return sessionId;
    }

    TenantCapacityAdmission.Request retainCapacityRequest(
        CanonicalGameplayAdmissionDecision decision,
        Supplier<RuntimePlayerAdmissionEntitlementEvidence> readCurrentEntitlement) {
      synchronized (lock) {
        if (prepared != decision) throw unavailable();
        if (capacity != null) return capacity;
        var entitlement = readCurrentEntitlement.get();
        var binding = decision.candidate();
        var target = decision.targetEvidence();
        var ownerContext =
            new TenantCapacityAdmission.PlayerContext(
                binding.accountId(),
                binding.tenantId(),
                binding.playableStateNamespaceId(),
                binding.gameInstanceId(),
                binding.characterId(),
                sessionId,
                target.realmId(),
                requestId,
                "SHARED");
        var offered =
            new TenantCapacityAdmission.Request(
                    new TenantCapacityAdmission.Identity(
                        binding.tenantId(), requestId, transitionId),
                    capacityAttemptId,
                    1,
                    target.targetNamespace(),
                    ownerContext,
                    TenantCapacityAdmission.Operation.CAPACITY_CREATING,
                    new TenantCapacityAdmission.Shape(0, 0, 0),
                    new TenantCapacityAdmission.Shape(1, 0, 0),
                    TenantCapacityAdmission.Evidence.player(entitlement),
                    1L,
                    null)
                .withDigest();
        OriginalNewCapacityExecution.requireOriginalNewRequest(offered);
        var leaseAuthority = decision.leaseEvidence().carrier().get("authorityTuple");
        if (!Objects.equals(offered.evidence().fields().get("authorityTuple"), leaseAuthority)) {
          throw unavailable();
        }
        capacity = offered;
        return offered;
      }
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Installed original NEW candidate is unavailable");
  }
}
