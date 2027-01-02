package net.firedevops.firemud.gamesession.repository;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayActorOrigins;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventoryEntry;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingProvisionalCasEvidence;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRuntimeActorReference.ActorOrigin;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Durable region timeline and owner-fence persistence, separate from the instance status row. */
final class CanonicalGameplayRegionRuntimeStatusRepository {
  private static final String TABLE = "game_session_region_runtime_status";
  private static final String PREPARATION_TABLE = "game_session_region_timeline_preparation";
  private static final String FENCE_SEQUENCE = "game_session_region_executor_fence_seq";
  private final DSLContext sourceDsl;
  static final String HUMAN_CAPTURE_SOURCE_KIND = "HUMAN_CAPTURE";
  static final String RUN_OWNED_FIXTURE_SOURCE_KIND = "RUN_OWNED_FIXTURE";
  private final DSLContext dsl;

  private final CanonicalGameplayOriginalNewCapacityExecutionBudget installationBudget;

  CanonicalGameplayRegionRuntimeStatusRepository(DSLContext dsl) {
    this(dsl, null);
  }

  private CanonicalGameplayRegionRuntimeStatusRepository(
      DSLContext dsl, CanonicalGameplayOriginalNewCapacityExecutionBudget installationBudget) {
    this.sourceDsl = Objects.requireNonNull(dsl, "dsl");
    this.installationBudget = installationBudget;
    this.dsl = installationBudget == null ? dsl : installationBudget.sql(dsl);
  }

  CanonicalGameplayRegionRuntimeStatusRepository forBudget(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return new CanonicalGameplayRegionRuntimeStatusRepository(sourceDsl, budget);
  }

  Optional<CanonicalGameplayRegionRuntimeStatus> find(Source source) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(source, "source");
    Record row =
        fetchStatus(
            "SELECT * FROM "
                + TABLE
                + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
            source.tenantId(),
            source.gameInstanceId(),
            source.regionId());
    if (row == null) return Optional.empty();
    CanonicalGameplayRegionRuntimeStatus status = toStatus(row);
    if (!matchesSource(status, source)
        || !CanonicalGameplayRegionRedisKeys.tenantRegionTag(
                status.tenantId(), status.gameInstanceId(), status.regionId())
            .equals(status.tenantRegionTag())) {
      throw unavailable();
    }
    return Optional.of(status);
  }

  /** Finds the exact completed transfer for a current installed owner generation. */
  Optional<UUID> findCompletedTransfer(CanonicalGameplayRegionRuntimeStatus installed) {
    requireNoAmbientTransaction();
    Record row =
        fetchStatus(
            "SELECT transfer_id,new_owner_id,new_lease_correlation"
                + " FROM game_session_region_owner_transfer"
                + " WHERE tenant_id=? AND game_instance_id=? AND region_id=? AND region_epoch=?"
                + " AND state='COMPLETED' AND new_owner_fence=?",
            installed.tenantId(),
            installed.gameInstanceId(),
            installed.regionId(),
            installed.regionEpoch(),
            installed.executorFence().longValueExact());
    if (row == null) return Optional.empty();
    if (!installed.ownerInstanceId().equals(row.get("new_owner_id", String.class))
        || !installed
            .leaseTokenCorrelation()
            .equals(row.get("new_lease_correlation", String.class))) throw unavailable();
    return Optional.of(row.get("transfer_id", UUID.class));
  }

  private Record fetchStatus(String query, Object... parameters) {
    if (installationBudget == null) return dsl.fetchOne(query, parameters);
    try {
      return dsl.transactionResult(configuration -> {
        DSLContext transaction = DSL.using(configuration);
        transaction.execute("SET TRANSACTION READ ONLY");
        installationBudget.boundPostgresReadTransaction(transaction);
        return transaction.fetchOne(query, parameters);
      });
    } catch (DataAccessException failure) {
      if ("57014".equals(failure.sqlState()) || "25P04".equals(failure.sqlState())) {
        throw CanonicalGameplayOriginalNewCapacityExecutionBudget.unavailable(failure);
      }
      throw failure;
    }
  }

  /** Persists the original nonadmitting first-timeline operation before any Redis mutation. */
  TimelinePreparation prepareInitialTimeline(
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolvedRegion,
      Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      CanonicalGameplayRegionLeaseRedisOwner.TimelineAbsenceProof absenceProof,
      Instant now) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(now, "now");
    if (absenceProof == null || !absenceProof.matches(source, incarnation)) throw unavailable();
    InitialTimelineInputs inputs =
        requireInitialTimelineInputs(
            evidence, worldRequest, resolvedRegion, source, incarnation, absenceProof.digest());
    try {
      TimelinePreparation prepared =
          dsl.transactionResult(configuration -> {
            DSLContext transaction = DSL.using(configuration);
            lockRegionScope(transaction, inputs.tenantRegionTag());
            Record existingStatus =
                transaction.fetchOne(
                    "SELECT * FROM "
                        + TABLE
                        + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                        + " FOR UPDATE",
                    source.tenantId(),
                    source.gameInstanceId(),
                    source.regionId());
            if (existingStatus != null) throw unavailable();
            Record existingTransition =
                transaction.fetchOne(
                    "SELECT * FROM " + PREPARATION_TABLE + " WHERE transition_id = ? FOR UPDATE",
                    evidence.transition().transitionId());
            if (existingTransition != null) {
              TimelinePreparation current = toTimelinePreparation(existingTransition);
              if (!matchesPreparation(current, evidence, inputs, source)
                  || current.phase == TimelinePreparationPhase.INSTALLED
                  || current.phase == TimelinePreparationPhase.SUPERSEDED) {
                throw unavailable();
              }
              return current;
            }
            supersedeUnfinishedStart(transaction, source, incarnation, absenceProof.lineage(), now);
            UUID operationId = UUID.randomUUID();
            transaction.execute(
                "INSERT INTO "
                    + PREPARATION_TABLE
                    + " (initialization_operation_id, transition_id, account_id, tenant_id,"
                    + " playable_state_namespace_id, character_id, playable_state_scope,"
                    + " game_instance_id, runtime_game_instance_id, binding_ref, session_id,"
                    + " binding_generation, canonical_region_id, region_id, tenant_region_tag,"
                    + " lifecycle_epoch, lifecycle_row_version, capture_id,"
                    + " lifecycle_request_bytes, graph_sha256, preparation_input_digest,"
                    + " assignment_uuid, assignment_intent_digest, world_source_digest,"
                    + " preparation_digest, stable_incarnation_scope_bytes,"
                    + " stable_incarnation_source_bytes, stable_incarnation_qualification_bytes,"
                    + " stable_incarnation_digest,"
                    + " timeline_preimage_state, timeline_absence_proof_digest, region_epoch,"
                    + " last_committed_tick_id, phase, created_at, updated_at, entity_created_origin, world_source_kind)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, -1, 'PREPARED', ?, ?, CAST(? AS jsonb), ?)",
                operationId,
                evidence.transition().transitionId(),
                evidence.candidate().identity().accountId(),
                evidence.candidate().identity().tenantId(),
                evidence.candidate().identity().playableStateNamespaceId(),
                evidence.candidate().identity().characterId(),
                evidence.candidate().identity().playableStateScope(),
                evidence.candidate().identity().gameInstanceId(),
                evidence.candidate().identity().runtimeGameInstanceId(),
                evidence.candidate().bindingRef().bytes(),
                evidence.candidate().identity().sessionId(),
                new BigDecimal(evidence.candidate().bindingGeneration()),
                source.canonicalRegionId(),
                source.regionId(),
                inputs.tenantRegionTag(),
                source.lifecycleEpoch(),
                source.lifecycleRowVersion(),
                captureParam(source.captureId()),
                source.lifecycleRequest().canonicalBytes(),
                graphParam(source.graphSha256()),
                source.preparationInputDigest(),
                CanonicalGameplayActorOrigins.assignmentId(inputs.actorOrigin()),
                CanonicalGameplayActorOrigins.assignmentDigest(inputs.actorOrigin()),
                inputs.worldSourceDigest(),
                inputs.preparationDigest(),
                inputs.incarnationScopeBytes(),
                inputs.incarnationSourceBytes(),
                inputs.incarnationQualificationBytes(),
                inputs.incarnationDigest(),
                absenceProof.preimageState(),
                inputs.absenceProofDigest(),
                java.sql.Timestamp.from(now),
                java.sql.Timestamp.from(now),
                CanonicalGameplayActorOrigins.creationJson(inputs.actorOrigin()),
                source.worldSourceKind());
            Record inserted =
                transaction.fetchOne(
                    "SELECT * FROM " + PREPARATION_TABLE + " WHERE transition_id = ?",
                    evidence.transition().transitionId());
            TimelinePreparation result = inserted == null ? null : toTimelinePreparation(inserted);
            if (result == null || !matchesPreparation(result, evidence, inputs, source)) {
              throw unavailable();
            }
            return result;
          });
      if (find(source).isPresent()) throw unavailable();
      return prepared;
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  /**
   * Gives an unfinished start's place to this one. The region has no owner row, so no tick can have
   * run and nobody was admitted on it. The old row stays as evidence that its attempt may have
   * reached Redis, and neither its late write nor its late completion can count any more.
   */
  private static void supersedeUnfinishedStart(
      DSLContext transaction,
      Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      CanonicalGameplayRegionLeaseRedisOwner.StartLineage proven,
      Instant now) {
    var rows = regionStarts(transaction, source, " FOR UPDATE");
    // Redis was read for exactly these starts. Anything newer needs a new read.
    if (!lineage(rows).equals(proven)) throw unavailable();
    if (rows.isEmpty()) return;
    var open =
        rows.stream()
            .map(CanonicalGameplayRegionRuntimeStatusRepository::toTimelinePreparation)
            .filter(start -> start.phase != TimelinePreparationPhase.SUPERSEDED)
            .toList();
    if (open.size() != 1
        || open.getFirst().phase == TimelinePreparationPhase.INSTALLED
        || !matchesRegionStart(open.getFirst(), source, incarnation)) {
      throw unavailable();
    }
    int updated =
        transaction.execute(
            "UPDATE "
                + PREPARATION_TABLE
                + " SET phase = 'SUPERSEDED', updated_at = ?"
                + " WHERE initialization_operation_id = ?",
            java.sql.Timestamp.from(now),
            open.getFirst().operationId);
    if (updated != 1) throw unavailable();
  }

  /**
   * Every start of a region that has no owner yet, and whether one is known to have reached Redis.
   */
  CanonicalGameplayRegionLeaseRedisOwner.StartLineage findStartLineage(Source source) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(source, "source");
    return dsl.transactionResult(
        configuration -> lineage(regionStarts(DSL.using(configuration), source, "")));
  }

  private static Result<Record> regionStarts(
      DSLContext transaction, Source source, String locking) {
    return transaction.fetch(
        "SELECT * FROM "
            + PREPARATION_TABLE
            + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
            + locking,
        source.tenantId(),
        source.gameInstanceId(),
        source.regionId());
  }

  private static CanonicalGameplayRegionLeaseRedisOwner.StartLineage lineage(Result<Record> rows) {
    return new CanonicalGameplayRegionLeaseRedisOwner.StartLineage(
        rows.stream()
            .map(row ->
                new CanonicalGameplayRegionLeaseRedisOwner.Start(
                    row.get("initialization_operation_id", UUID.class),
                    row.get("preparation_digest", String.class)))
            .collect(Collectors.toUnmodifiableSet()),
        // A later start can prove the baseline even if the original writer lost its reply.
        rows.stream()
            .anyMatch(row ->
                row.get("redis_meta_digest") != null
                    || "STARTED".equals(row.get("timeline_preimage_state", String.class))));
  }

  Optional<TimelinePreparation> findTimelinePreparation(Source source) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(source, "source");
    String tag =
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(
            source.tenantId(), source.gameInstanceId(), source.regionId());
    Record row =
        fetchStatus(
            "SELECT * FROM "
                + PREPARATION_TABLE
                + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                + " AND phase <> 'SUPERSEDED'",
            source.tenantId(),
            source.gameInstanceId(),
            source.regionId());
    if (row == null) return Optional.empty();
    TimelinePreparation preparation = toTimelinePreparation(row);
    if (!sameRegionSource(preparation.source, source) || !preparation.tenantRegionTag.equals(tag)) {
      throw unavailable();
    }
    return Optional.of(preparation);
  }

  /**
   * Matches the immutable region initialization source without treating a later lifecycle read's
   * request correlation id as a different region. The stored first request and digest remain
   * unchanged; all target, release, descriptor, lifecycle and region evidence stays exact.
   */
  boolean matchesInstalledTimelineInitialization(
      TimelinePreparation preparation,
      Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation) {
    return matchesRegionStart(preparation, source, incarnation);
  }

  private static boolean matchesRegionStart(
      TimelinePreparation preparation,
      Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation) {
    Objects.requireNonNull(preparation, "preparation");
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(incarnation, "incarnation");
    String tag =
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(
            source.tenantId(), source.gameInstanceId(), source.regionId());
    return sameRegionSource(preparation.source, source)
        && preparation.tenantRegionTag.equals(tag)
        && preparation.matchesIncarnation(incarnation)
        && preparation.regionEpoch == 1L
        && preparation.lastCommittedTickId == -1L;
  }

  boolean matchesCurrentInstalledTimelineInitialization(
      TimelinePreparation expected,
      TimelinePreparation current,
      Source candidateSource,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      CanonicalGameplayRegionRuntimeStatus status) {
    Objects.requireNonNull(expected, "expectedPreparation");
    Objects.requireNonNull(current, "currentPreparation");
    Objects.requireNonNull(candidateSource, "candidateSource");
    Objects.requireNonNull(incarnation, "incarnation");
    Objects.requireNonNull(status, "status");
    String expectedMetaDigest =
        CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
            current.tenantRegionTag, current.operationId, current.sourceDigest());
    return samePreparation(expected, current)
        && matchesInstalledTimelineInitialization(current, candidateSource, incarnation)
        && current.phase == TimelinePreparationPhase.INSTALLED
        && current.leaseTokenCorrelation != null
        && current.leaseTokenCorrelation.equals(status.leaseTokenCorrelation())
        && current.executorFence != null
        && status.executorFence().equals(current.executorFence)
        && current.redisMetaDigest != null
        && current.redisMetaDigest.equals(expectedMetaDigest)
        && matchesSource(status, current.source)
        && status.regionEpoch() == current.regionEpoch
        && status.lastCommittedTickId() >= current.lastCommittedTickId;
  }

  boolean matchesTimelinePreparation(
      TimelinePreparation preparation,
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolvedRegion,
      Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation) {
    Objects.requireNonNull(preparation, "preparation");
    InitialTimelineInputs inputs =
        requireInitialTimelineInputs(
            evidence,
            worldRequest,
            resolvedRegion,
            source,
            incarnation,
            preparation.absenceProofDigest);
    return matchesPreparation(preparation, evidence, inputs, source);
  }

  /** The durable PREPARED-to-INITIALIZING transition grants the sole permission to create meta. */
  Optional<InitialInitializationPermit> beginInitialTimeline(
      TimelinePreparation preparation, Instant now) {
    return claimInitialTimeline(preparation, now, null, null, () -> {});
  }

  Optional<InitialInitializationPermit> beginInitialTimeline(
      TimelinePreparation preparation,
      Instant now,
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayBindingProvisionalCasEvidence expectedBinding,
      Runnable beforeClaim) {
    Objects.requireNonNull(bindingInventory, "bindingInventory");
    Objects.requireNonNull(expectedBinding, "expectedBinding");
    Objects.requireNonNull(beforeClaim, "beforeClaim");
    if (!preparation.transitionId.equals(expectedBinding.transition().transitionId())
        || !Arrays.equals(preparation.bindingRef, expectedBinding.candidate().bindingRef().bytes())
        || !preparation.bindingGeneration.equals(expectedBinding.candidate().bindingGeneration())) {
      throw unavailable();
    }
    return claimInitialTimeline(preparation, now, bindingInventory, expectedBinding, beforeClaim);
  }

  private Optional<InitialInitializationPermit> claimInitialTimeline(
      TimelinePreparation preparation,
      Instant now,
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayBindingProvisionalCasEvidence expectedBinding,
      Runnable beforeClaim) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(preparation, "preparation");
    Objects.requireNonNull(now, "now");
    DSLContext claimSql =
        installationBudget == null
            ? dsl
            : installationBudget.sqlWithCommitGuard(sourceDsl, beforeClaim);
    // A failed or ambiguous commit never returns its permit.
    return claimSql.transactionResult(configuration -> {
      DSLContext transaction = DSL.using(configuration);
      // Match bridge authorization: inventory and instance runtime before region, then binding.
      if (bindingInventory != null) {
        bindingInventory.lockInitialTimelineBindingScope(transaction, expectedBinding);
      }
      lockRegionScope(transaction, preparation.tenantRegionTag);
      if (transaction.fetchOne(
              "SELECT 1 FROM "
                  + TABLE
                  + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ? FOR UPDATE",
              preparation.source.tenantId(),
              preparation.source.gameInstanceId(),
              preparation.source.regionId())
          != null) {
        throw unavailable();
      }
      Record row =
          transaction.fetchOne(
              "SELECT * FROM "
                  + PREPARATION_TABLE
                  + " WHERE initialization_operation_id = ? FOR UPDATE",
              preparation.operationId);
      if (row == null) throw unavailable();
      TimelinePreparation current = toTimelinePreparation(row);
      if (!samePreparation(preparation, current)) throw unavailable();
      if (current.phase != TimelinePreparationPhase.PREPARED) return Optional.empty();
      if (bindingInventory != null) {
        bindingInventory.requireCurrentInitialTimelineBinding(transaction, expectedBinding);
      }
      // Lock waits and source checks cannot consume the installation deadline and still
      // grant irreversible permission to create Redis meta.
      if (installationBudget != null) installationBudget.check();
      // The frozen Redis cutoff can precede the local budget by the TIME reply latency.
      beforeClaim.run();
      var permit = new InitialInitializationPermit(current.operationId, current.sourceDigest());
      int updated =
          transaction.execute(
              "UPDATE "
                  + PREPARATION_TABLE
                  + " SET phase = 'INITIALIZING', initialization_claim_generation = ?, updated_at = ?"
                  + " WHERE initialization_operation_id = ? AND phase = 'PREPARED'",
              permit.generation(),
              java.sql.Timestamp.from(now),
              current.operationId);
      if (updated != 1) throw unavailable();
      return Optional.of(permit);
    });
  }

  /** Records the baseline of exactly this claim, and only while its start still counts. */
  TimelinePreparation markRedisInitialized(
      TimelinePreparation preparation,
      UUID claimGeneration,
      String leaseTokenCorrelation,
      String redisMetaDigest,
      Instant now) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(preparation, "preparation");
    Objects.requireNonNull(claimGeneration, "claimGeneration");
    requireDigest(leaseTokenCorrelation);
    requireDigest(redisMetaDigest);
    Objects.requireNonNull(now, "now");
    String expectedMetaDigest =
        CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
            preparation.tenantRegionTag, preparation.operationId, preparation.sourceDigest());
    if (!expectedMetaDigest.equals(redisMetaDigest)) throw unavailable();
    return updatePreparationAfterRedis(
        preparation, claimGeneration, leaseTokenCorrelation, redisMetaDigest, null, null, now);
  }

  TimelinePreparation markTimelineInstalled(
      TimelinePreparation preparation,
      CanonicalGameplayRegionRuntimeStatus installed,
      Instant now) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(preparation, "preparation");
    Objects.requireNonNull(installed, "installed");
    Objects.requireNonNull(now, "now");
    if (!matchesSource(installed, preparation.source)
        || !installed.tenantRegionTag().equals(preparation.tenantRegionTag)
        || installed.regionEpoch() != 1L) {
      throw unavailable();
    }
    return updatePreparationAfterRedis(
        preparation,
        preparation.initializationClaimGeneration,
        installed.leaseTokenCorrelation(),
        preparation.redisMetaDigest,
        installed.executorFence().longValueExact(),
        installed,
        now);
  }

  boolean hasExactInstalledTimeline(
      TimelinePreparation preparation, CanonicalGameplayRegionRuntimeStatus status) {
    String expectedMetaDigest =
        CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
            preparation.tenantRegionTag, preparation.operationId, preparation.sourceDigest());
    return findTimelinePreparation(preparation.source)
        .filter(current ->
            samePreparation(preparation, current)
                && current.phase == TimelinePreparationPhase.INSTALLED
                && Objects.equals(
                    current.initializationClaimGeneration,
                    preparation.initializationClaimGeneration)
                && status.leaseTokenCorrelation().equals(current.leaseTokenCorrelation)
                && status.executorFence().equals(current.executorFence)
                && expectedMetaDigest.equals(current.redisMetaDigest))
        .isPresent();
  }

  private TimelinePreparation updatePreparationAfterRedis(
      TimelinePreparation preparation,
      UUID claimGeneration,
      String leaseTokenCorrelation,
      String redisMetaDigest,
      Long executorFence,
      CanonicalGameplayRegionRuntimeStatus expectedInstalled,
      Instant now) {
    try {
      return dsl.transactionResult(configuration -> {
        DSLContext transaction = DSL.using(configuration);
        return updatePreparationAfterRedis(
            transaction,
            preparation,
            claimGeneration,
            leaseTokenCorrelation,
            redisMetaDigest,
            executorFence,
            expectedInstalled,
            now);
      });
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private TimelinePreparation updatePreparationAfterRedis(
      DSLContext transaction,
      TimelinePreparation preparation,
      UUID claimGeneration,
      String leaseTokenCorrelation,
      String redisMetaDigest,
      Long executorFence,
      CanonicalGameplayRegionRuntimeStatus expectedInstalled,
      Instant now) {
    lockRegionScope(transaction, preparation.tenantRegionTag);
    Record currentStatus =
        transaction.fetchOne(
            "SELECT * FROM "
                + TABLE
                + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ? FOR UPDATE",
            preparation.source.tenantId(),
            preparation.source.gameInstanceId(),
            preparation.source.regionId());
    Record row =
        transaction.fetchOne(
            "SELECT * FROM "
                + PREPARATION_TABLE
                + " WHERE initialization_operation_id = ? FOR UPDATE",
            preparation.operationId);
    if (row == null) throw unavailable();
    TimelinePreparation current = toTimelinePreparation(row);
    if (!samePreparation(preparation, current)
        || !Objects.equals(claimGeneration, current.initializationClaimGeneration)) {
      throw unavailable();
    }
    String expectedMetaDigest =
        CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
            current.tenantRegionTag, current.operationId, current.sourceDigest());
    if (!expectedMetaDigest.equals(redisMetaDigest)
        || current.redisMetaDigest != null && !current.redisMetaDigest.equals(redisMetaDigest)) {
      throw unavailable();
    }
    String nextPhase;
    if (executorFence == null) {
      if (currentStatus != null
          || (current.phase != TimelinePreparationPhase.INITIALIZING
              && current.phase != TimelinePreparationPhase.REDIS_INITIALIZED)) {
        throw unavailable();
      }
      nextPhase = "REDIS_INITIALIZED";
    } else {
      if (currentStatus == null
          || (current.phase != TimelinePreparationPhase.REDIS_INITIALIZED
              && current.phase != TimelinePreparationPhase.INSTALLED)) {
        throw unavailable();
      }
      CanonicalGameplayRegionRuntimeStatus status = toStatus(currentStatus);
      if (!status.equals(expectedInstalled)
          || !matchesSource(status, preparation.source)
          || status.executorFence().longValueExact() != executorFence
          || !status.leaseTokenCorrelation().equals(leaseTokenCorrelation)) {
        throw unavailable();
      }
      if (current.phase == TimelinePreparationPhase.INSTALLED
          && status.executorFence().equals(current.executorFence)
          && leaseTokenCorrelation.equals(current.leaseTokenCorrelation)
          && redisMetaDigest.equals(current.redisMetaDigest)) {
        return current;
      }
      nextPhase = "INSTALLED";
    }
    int updated =
        transaction.execute(
            "UPDATE "
                + PREPARATION_TABLE
                + " SET phase = ?, lease_token_correlation = ?, executor_fence = ?,"
                + " redis_meta_digest = ?, updated_at = ?"
                + " WHERE initialization_operation_id = ?",
            nextPhase,
            leaseTokenCorrelation,
            executorFence,
            redisMetaDigest,
            java.sql.Timestamp.from(now),
            current.operationId);
    if (updated != 1) throw unavailable();
    return toTimelinePreparation(
        Objects.requireNonNull(
            transaction.fetchOne(
                "SELECT * FROM " + PREPARATION_TABLE + " WHERE initialization_operation_id = ?",
                current.operationId),
            "region timeline preparation must survive phase readback"));
  }

  private static InitialTimelineInputs requireInitialTimelineInputs(
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolvedRegion,
      Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      String absenceProofDigest) {
    Objects.requireNonNull(evidence, "evidence");
    Objects.requireNonNull(worldRequest, "worldRequest");
    Objects.requireNonNull(resolvedRegion, "resolvedRegion");
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(incarnation, "incarnation");
    if (!CanonicalGameplayRegionIncarnationSource.RegionScope.from(source)
            .equals(incarnation.scope())
        || absenceProofDigest == null
        || !absenceProofDigest.matches("[0-9a-f]{64}")) {
      throw unavailable();
    }
    var identity = evidence.candidate().identity();
    var assignment = resolvedRegion.lifecycleAssignment();
    var target = worldRequest.getExpectedTarget();
    ActorOrigin actorOrigin = CanonicalGameplayActorOrigins.fromWorldRequest(worldRequest);
    if (evidence.transition().status()
            != CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL
        || evidence.candidate().lifecycle()
            != CanonicalGameplayBindingInventoryEntry.Lifecycle.PROVISIONAL
        || evidence.expectedPrior() != null
        || evidence.transition().expectedPriorBindingRef() != null
        || evidence.transition().expectedPriorBindingGeneration() != null
        || !evidence.transition().transitionId().equals(evidence.candidate().transitionId())
        || !worldRequest.hasExpectedTarget()
        || !worldRequest.getUnknownFields().asMap().isEmpty()
        || !target.getUnknownFields().asMap().isEmpty()
        || !identity.accountId().toString().equals(worldRequest.getCanonicalAccountUuid())
        || !identity.characterId().toString().equals(worldRequest.getCharacterUuid())
        || !identity.tenantId().toString().equals(target.getCanonicalTenantUuid())
        || !identity.gameInstanceId().toString().equals(target.getGameInstanceId())
        || !identity
            .playableStateNamespaceId()
            .toString()
            .equals(target.getPlayableStateNamespaceUuid())
        || !"SHARED".equals(identity.playableStateScope())
        || !identity.tenantId().equals(source.tenantId())
        || !identity.gameInstanceId().equals(source.gameInstanceId())
        || !identity.regionId().equals(source.regionId())
        || !identity.regionEpoch().equals(BigInteger.ONE)
        || !source.canonicalRegionId().equals(resolvedRegion.canonicalRegionInstanceId())
        || !source.regionId().equals(resolvedRegion.operationalRegionId())
        || !source.regionId().equals(assignment.operationalRegionId())
        || !source.lifecycleRequest().equals(assignment.request())
        || source.lifecycleEpoch() != assignment.lifecycleEpoch()
        || source.lifecycleRowVersion() != assignment.lifecycleRowVersion()
        || !Objects.equals(source.captureId(), assignment.captureId())
        || !Objects.equals(source.graphSha256(), assignment.graphSha256())
        || !source.preparationInputDigest().equals(assignment.preparationInputDigest())
        || !identity.tenantId().equals(assignment.request().canonicalTenantId())
        || !identity.gameInstanceId().equals(assignment.request().canonicalGameInstanceId())
        || !identity.regionId().equals(assignment.operationalRegionId())) {
      throw unavailable();
    }
    String tag =
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(
            source.tenantId(), source.gameInstanceId(), source.regionId());
    String worldDigest =
        CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(worldRequest, resolvedRegion);
    String preparationDigest =
        CanonicalGameplayRegionBindingBridgeProofs.timelinePreparationDigest(
            evidence,
            worldRequest,
            resolvedRegion,
            source,
            worldDigest,
            incarnation,
            absenceProofDigest);
    return new InitialTimelineInputs(
        tag,
        actorOrigin,
        worldDigest,
        preparationDigest,
        incarnation.scopeBytes(),
        incarnation.stableCanonicalBytes(),
        incarnation.timelineInitializationQualification().canonicalBytes(),
        incarnation.digest(),
        absenceProofDigest);
  }

  private static boolean matchesPreparation(
      TimelinePreparation preparation,
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      InitialTimelineInputs inputs,
      Source source) {
    var identity = evidence.candidate().identity();
    return preparation.transitionId.equals(evidence.transition().transitionId())
        && preparation.source.equals(source)
        && preparation.tenantRegionTag.equals(inputs.tenantRegionTag())
        && preparation.accountId.equals(identity.accountId())
        && preparation.tenantId.equals(identity.tenantId())
        && preparation.playableStateNamespaceId.equals(identity.playableStateNamespaceId())
        && preparation.characterId.equals(identity.characterId())
        && preparation.playableStateScope.equals(identity.playableStateScope())
        && preparation.gameInstanceId.equals(identity.gameInstanceId())
        && preparation.runtimeGameInstanceId == identity.runtimeGameInstanceId()
        && Arrays.equals(preparation.bindingRef, evidence.candidate().bindingRef().bytes())
        && preparation.sessionId.equals(identity.sessionId())
        && preparation.bindingGeneration.equals(evidence.candidate().bindingGeneration())
        && preparation.actorOrigin.equals(inputs.actorOrigin())
        && preparation.worldSourceDigest.equals(inputs.worldSourceDigest())
        && preparation.preparationDigest.equals(inputs.preparationDigest())
        && Arrays.equals(preparation.incarnationScopeBytes, inputs.incarnationScopeBytes())
        && Arrays.equals(preparation.incarnationSourceBytes, inputs.incarnationSourceBytes())
        && Arrays.equals(
            preparation.incarnationQualificationBytes, inputs.incarnationQualificationBytes())
        && preparation.incarnationDigest.equals(inputs.incarnationDigest())
        && preparation.absenceProofDigest.equals(inputs.absenceProofDigest());
  }

  private static boolean samePreparation(TimelinePreparation expected, TimelinePreparation actual) {
    return expected.operationId.equals(actual.operationId)
        && expected.transitionId.equals(actual.transitionId)
        && expected.source.equals(actual.source)
        && expected.preparationDigest.equals(actual.preparationDigest)
        && expected.worldSourceDigest.equals(actual.worldSourceDigest)
        && expected.tenantRegionTag.equals(actual.tenantRegionTag)
        && Arrays.equals(expected.incarnationScopeBytes, actual.incarnationScopeBytes)
        && Arrays.equals(expected.incarnationSourceBytes, actual.incarnationSourceBytes)
        && Arrays.equals(
            expected.incarnationQualificationBytes, actual.incarnationQualificationBytes)
        && expected.incarnationDigest.equals(actual.incarnationDigest)
        && expected.timelinePreimageState.equals(actual.timelinePreimageState)
        && expected.absenceProofDigest.equals(actual.absenceProofDigest);
  }

  private static void lockRegionScope(DSLContext transaction, String tenantRegionTag) {
    String key = "game-session-region-owner-install:v1:" + tenantRegionTag;
    transaction.fetch("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", key);
  }

  private static TimelinePreparation toTimelinePreparation(Record row) {
    Source source =
        new Source(
            row.get("tenant_id", UUID.class),
            row.get("game_instance_id", UUID.class),
            row.get("canonical_region_id", UUID.class),
            row.get("region_id", UUID.class),
            row.get("lifecycle_epoch", Long.class),
            row.get("lifecycle_row_version", Long.class),
            WorldCanonicalInstanceLifecycleEvidence.Request.fromStored(
                row.get("lifecycle_request_bytes", byte[].class)),
            row.get("capture_id", UUID.class),
            row.get("graph_sha256", String.class),
            row.get("preparation_input_digest", String.class),
            row.get("world_source_kind", String.class));
    Long fence = row.get("executor_fence", Long.class);
    return new TimelinePreparation(
        row.get("initialization_operation_id", UUID.class),
        row.get("transition_id", UUID.class),
        row.get("account_id", UUID.class),
        row.get("tenant_id", UUID.class),
        row.get("playable_state_namespace_id", UUID.class),
        row.get("character_id", UUID.class),
        row.get("playable_state_scope", String.class),
        row.get("game_instance_id", UUID.class),
        row.get("runtime_game_instance_id", Long.class),
        row.get("binding_ref", byte[].class),
        row.get("session_id", String.class),
        new BigInteger(row.get("binding_generation", java.math.BigDecimal.class).toPlainString()),
        CanonicalGameplayActorOrigins.fromStored(
            row.get("assignment_uuid", UUID.class),
            row.get("assignment_intent_digest", String.class),
            row.get("entity_created_origin", String.class)),
        row.get("canonical_region_id", UUID.class),
        row.get("region_id", UUID.class),
        row.get("tenant_region_tag", String.class),
        source,
        row.get("world_source_digest", String.class),
        row.get("preparation_digest", String.class),
        row.get("stable_incarnation_scope_bytes", byte[].class),
        row.get("stable_incarnation_source_bytes", byte[].class),
        row.get("stable_incarnation_qualification_bytes", byte[].class),
        row.get("stable_incarnation_digest", String.class),
        row.get("timeline_preimage_state", String.class),
        row.get("timeline_absence_proof_digest", String.class),
        row.get("region_epoch", Long.class),
        row.get("last_committed_tick_id", Long.class),
        TimelinePreparationPhase.valueOf(row.get("phase", String.class)),
        row.get("initialization_claim_generation", UUID.class),
        row.get("lease_token_correlation", String.class),
        fence == null ? null : BigInteger.valueOf(fence),
        row.get("redis_meta_digest", String.class),
        row.get("updated_at", OffsetDateTime.class).toInstant());
  }

  private record InitialTimelineInputs(
      String tenantRegionTag,
      ActorOrigin actorOrigin,
      String worldSourceDigest,
      String preparationDigest,
      byte[] incarnationScopeBytes,
      byte[] incarnationSourceBytes,
      byte[] incarnationQualificationBytes,
      String incarnationDigest,
      String absenceProofDigest) {
    private InitialTimelineInputs {
      incarnationScopeBytes = incarnationScopeBytes.clone();
      incarnationSourceBytes = incarnationSourceBytes.clone();
      incarnationQualificationBytes = incarnationQualificationBytes.clone();
    }

    @Override
    public byte[] incarnationScopeBytes() {
      return incarnationScopeBytes.clone();
    }

    @Override
    public byte[] incarnationSourceBytes() {
      return incarnationSourceBytes.clone();
    }

    @Override
    public byte[] incarnationQualificationBytes() {
      return incarnationQualificationBytes.clone();
    }
  }

  /** Installs a new durable fence for an already acquired and source-bound Redis grant. */
  CanonicalGameplayRegionRuntimeStatus installOwner(
      Source source,
      long expectedRegionEpoch,
      CanonicalGameplayRegionRuntimeStatus prior,
      String leaseTokenCorrelation,
      String ownerService,
      String ownerInstanceId,
      Instant now) {
    return installOwner(
        source,
        expectedRegionEpoch,
        prior,
        leaseTokenCorrelation,
        ownerService,
        ownerInstanceId,
        now,
        null);
  }

  CanonicalGameplayRegionRuntimeStatus installOwner(
      Source source,
      long expectedRegionEpoch,
      CanonicalGameplayRegionRuntimeStatus prior,
      String leaseTokenCorrelation,
      String ownerService,
      String ownerInstanceId,
      Instant now,
      CanonicalGameplayRegionOwnerTransferRepository.Completion transferProof) {
    return installOwner(
        source,
        expectedRegionEpoch,
        prior,
        leaseTokenCorrelation,
        ownerService,
        ownerInstanceId,
        now,
        transferProof,
        null);
  }

  CanonicalGameplayRegionRuntimeStatus installOwner(
      Source source,
      long expectedRegionEpoch,
      CanonicalGameplayRegionRuntimeStatus prior,
      String leaseTokenCorrelation,
      String ownerService,
      String ownerInstanceId,
      Instant now,
      CanonicalGameplayRegionOwnerTransferRepository.Completion transferProof,
      TimelinePreparation handoffPreparation) {
    return installOwner(
        source,
        expectedRegionEpoch,
        prior,
        leaseTokenCorrelation,
        ownerService,
        ownerInstanceId,
        now,
        transferProof,
        handoffPreparation,
        null);
  }

  record ProvisionalInstallationSource(
      CanonicalGameplayBindingInventoryRepository inventory,
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal frozenProvisional) {
    ProvisionalInstallationSource(
        CanonicalGameplayBindingInventoryRepository inventory,
        CanonicalGameplayBindingProvisionalCasEvidence evidence) {
      this(inventory, Objects.requireNonNull(evidence), null);
    }

    ProvisionalInstallationSource(
        CanonicalGameplayBindingInventoryRepository inventory,
        CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal frozenProvisional) {
      this(inventory, null, Objects.requireNonNull(frozenProvisional));
    }

    void lock(DSLContext transaction) {
      if (frozenProvisional == null) {
        inventory.lockInitialTimelineBindingScope(transaction, evidence);
      } else {
        var candidate = frozenProvisional.candidate();
        inventory.lockInitialTimelineBindingScope(
            transaction, candidate.bindingDecisionId(), candidate.bindingIdentity().bindingRef());
      }
    }

    void requireCurrent(
        DSLContext transaction, CanonicalGameplayRegionOwnerTransferRepository.Completion proof) {
      if (frozenProvisional == null) {
        inventory.requireCurrentInitialTimelineBinding(transaction, evidence);
      } else {
        if (proof == null) throw unavailable();
        proof.requireCapturedOriginal(transaction, frozenProvisional);
        inventory.requireFrozenProvisionalRegionTransferCandidate(transaction, frozenProvisional);
      }
    }
  }

  CanonicalGameplayRegionRuntimeStatus installOwner(
      Source source,
      long expectedRegionEpoch,
      CanonicalGameplayRegionRuntimeStatus prior,
      String leaseTokenCorrelation,
      String ownerService,
      String ownerInstanceId,
      Instant now,
      CanonicalGameplayRegionOwnerTransferRepository.Completion transferProof,
      TimelinePreparation handoffPreparation,
      ProvisionalInstallationSource provisionalSource) {
    requireNoAmbientTransaction();
    if (handoffPreparation != null && !sameRegionSource(source, handoffPreparation.source)) {
      throw unavailable();
    }
    Objects.requireNonNull(source, "source");
    requireDigest(leaseTokenCorrelation);
    requireText(ownerService);
    requireText(ownerInstanceId);
    Objects.requireNonNull(now, "now");
    if (expectedRegionEpoch <= 0L) throw unavailable();
    if ((prior == null && expectedRegionEpoch != 1L)
        || (prior != null
            && (prior.regionEpoch() != expectedRegionEpoch || !matchesSource(prior, source)))) {
      throw unavailable();
    }
    String expectedTag =
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(
            source.tenantId(), source.gameInstanceId(), source.regionId());
    if (prior != null && !expectedTag.equals(prior.tenantRegionTag())) throw unavailable();
    if (prior != null
        && !prior.leaseTokenCorrelation().equals(leaseTokenCorrelation)
        && handoffPreparation == null) {
      throw unavailable();
    }

    try {
      return dsl.transactionResult(configuration -> {
        DSLContext transaction = DSL.using(configuration);
        transaction.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
        if (provisionalSource != null) {
          // The provisional binding lock already acquires the inventory revision first.
          provisionalSource.lock(transaction);
        } else if (transferProof != null) {
          CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(transaction);
        }
        lockRegionScope(transaction, expectedTag);
        Record currentRow =
            transaction.fetchOne(
                "SELECT * FROM "
                    + TABLE
                    + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ? FOR UPDATE",
                source.tenantId(),
                source.gameInstanceId(),
                source.regionId());
        if (provisionalSource != null) provisionalSource.requireCurrent(transaction, transferProof);
        CanonicalGameplayRegionRuntimeStatus current =
            currentRow == null ? null : toStatus(currentRow);
        if (current != null) {
          if (!matchesSource(current, source) || !expectedTag.equals(current.tenantRegionTag())) {
            throw unavailable();
          }
          if (current.leaseTokenCorrelation().equals(leaseTokenCorrelation)) {
            if (matchesLeaseGeneration(
                current,
                expectedRegionEpoch,
                leaseTokenCorrelation,
                ownerService,
                ownerInstanceId)) {
              return current;
            }
            throw unavailable();
          }
          if (prior == null || current.paused() || !current.equals(prior)) {
            throw new ExistingOwnerReplacementRefused();
          }
          requireCurrentInstalledTimeline(transaction, handoffPreparation, current);
          // The caller must hold the fresh Redis grant for this exact region generation.
          // An ordinary replacement cannot take unresolved predecessor execution custody.
          // Where a frozen transfer exists, the completion checks below still govern.
          // Capacity authorization takes this same row lock before creating that custody.
          if (transaction.fetchExists(
                  DSL.selectOne()
                      .from(
                          DSL.table("game_session_original_new_capacity_execution").as("execution"))
                      .join(
                          DSL.table("game_session_canonical_binding_region_bridge_obligation")
                              .as("binding"))
                      .on(
                          DSL.field("binding.transition_id")
                              .eq(DSL.field("execution.transition_id")))
                      .where(DSL.field("binding.tenant_id").eq(source.tenantId()))
                      .and(DSL.field("binding.game_instance_id").eq(source.gameInstanceId()))
                      .and(DSL.field("binding.region_id").eq(source.regionId()))
                      .and(DSL.field("execution.status").in("INSTALL_DISPATCHED", "AUTHORIZED")))
              && transferProof == null) {
            throw unavailable();
          }
        } else if (prior != null || expectedRegionEpoch != 1L) {
          throw unavailable();
        }

        if (transferProof != null) transferProof.requireFresh();
        // The physical origin proof is bound to the exact successor fence published here.
        Long reservedFence = transferProof == null ? null : transferProof.reservedFence();
        Record fenceRow =
            reservedFence == null
                ? transaction.fetchOne("SELECT nextval('" + FENCE_SEQUENCE + "') AS fence")
                : null;
        Long fence =
            reservedFence == null
                ? (fenceRow == null ? null : fenceRow.get("fence", Long.class))
                : reservedFence;
        if (fence == null || fence <= 0L) throw unavailable();
        if (transferProof != null) {
          if (current == null) throw unavailable();
          CanonicalGameplayRegionOwnerTransferRepository.requireAndComplete(
              transaction,
              transferProof,
              source,
              current,
              ownerInstanceId,
              fence,
              leaseTokenCorrelation);
        } else if (current != null
            && CanonicalGameplayRegionOwnerTransferRepository.frozen(
                transaction, current.tenantId(), current.gameInstanceId(), current.regionId())) {
          CanonicalGameplayRegionOwnerTransferRepository.completeTerminalOnly(
              transaction, current, ownerInstanceId, fence, leaseTokenCorrelation);
        }
        Record installed;
        if (current == null) {
          if (expectedRegionEpoch != 1L) throw unavailable();
          installed =
              transaction.fetchOne(
                  "INSERT INTO "
                      + TABLE
                      + " (tenant_id, game_instance_id, canonical_region_id, region_id,"
                      + " tenant_region_tag, lifecycle_epoch, lifecycle_row_version, capture_id,"
                      + " lifecycle_request_bytes, graph_sha256, preparation_input_digest,"
                      + " region_epoch, executor_fence,"
                      + " lease_token_correlation, owner_service, owner_instance_id, paused,"
                      + " last_committed_tick_id, updated_at, world_source_kind)"
                      + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, false, -1, ?, ?)"
                      + " ON CONFLICT (tenant_id, game_instance_id, region_id) DO NOTHING"
                      + " RETURNING *",
                  source.tenantId(),
                  source.gameInstanceId(),
                  source.canonicalRegionId(),
                  source.regionId(),
                  expectedTag,
                  source.lifecycleEpoch(),
                  source.lifecycleRowVersion(),
                  captureParam(source.captureId()),
                  source.lifecycleRequest().canonicalBytes(),
                  graphParam(source.graphSha256()),
                  source.preparationInputDigest(),
                  fence,
                  leaseTokenCorrelation,
                  ownerService,
                  ownerInstanceId,
                  localDateTime(now),
                  source.worldSourceKind());
        } else {
          installed =
              transaction.fetchOne(
                  "UPDATE "
                      + TABLE
                      + " SET executor_fence = ?, lease_token_correlation = ?,"
                      + " owner_service = ?, owner_instance_id = ?, updated_at = ?"
                      + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                      + " AND tenant_region_tag = ? AND canonical_region_id = ?"
                      + " AND lifecycle_epoch = ? AND lifecycle_row_version = ?"
                      + " AND capture_id IS NOT DISTINCT FROM ? AND lifecycle_request_bytes = ?"
                      + " AND graph_sha256 IS NOT DISTINCT FROM ? AND world_source_kind = ?"
                      + " AND preparation_input_digest = ? AND region_epoch = ?"
                      + " AND executor_fence = ? AND lease_token_correlation = ?"
                      + " AND owner_service = ? AND owner_instance_id = ? AND paused = ?"
                      + " AND last_committed_tick_id = ?"
                      + " AND last_committed_tick_batch_id IS NOT DISTINCT FROM ?"
                      + " RETURNING *",
                  fence,
                  leaseTokenCorrelation,
                  ownerService,
                  ownerInstanceId,
                  localDateTime(now),
                  current.tenantId(),
                  current.gameInstanceId(),
                  current.regionId(),
                  current.tenantRegionTag(),
                  current.canonicalRegionId(),
                  current.lifecycleEpoch(),
                  current.lifecycleRowVersion(),
                  captureParam(current.captureId()),
                  current.lifecycleRequest().canonicalBytes(),
                  graphParam(current.graphSha256()),
                  source.worldSourceKind(),
                  current.preparationInputDigest(),
                  current.regionEpoch(),
                  current.executorFence().longValueExact(),
                  current.leaseTokenCorrelation(),
                  current.ownerService(),
                  current.ownerInstanceId(),
                  current.paused(),
                  current.lastCommittedTickId(),
                  current.lastCommittedTickBatchId());
        }
        if (installed == null) throw unavailable();
        CanonicalGameplayRegionRuntimeStatus result = toStatus(installed);
        if (!matchesSource(result, source)
            || result.regionEpoch() != expectedRegionEpoch
            || !result.executorFence().equals(BigInteger.valueOf(fence))
            || !result.leaseTokenCorrelation().equals(leaseTokenCorrelation)
            || !result.tenantRegionTag().equals(expectedTag)) {
          throw unavailable();
        }
        if (handoffPreparation != null) {
          updatePreparationAfterRedis(
              transaction,
              handoffPreparation,
              handoffPreparation.initializationClaimGeneration,
              leaseTokenCorrelation,
              handoffPreparation.redisMetaDigest,
              fence,
              result,
              now);
        }
        if (transferProof != null) transferProof.requireFresh();
        return result;
      });
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private void requireCurrentInstalledTimeline(
      DSLContext transaction,
      TimelinePreparation preparation,
      CanonicalGameplayRegionRuntimeStatus current) {
    if (preparation == null) throw unavailable();
    Record row =
        transaction.fetchOne(
            "SELECT * FROM "
                + PREPARATION_TABLE
                + " WHERE initialization_operation_id = ? FOR UPDATE",
            preparation.operationId);
    if (row == null) throw unavailable();
    TimelinePreparation retained = toTimelinePreparation(row);
    String expectedMetaDigest =
        CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
            retained.tenantRegionTag, retained.operationId, retained.sourceDigest());
    if (!samePreparation(preparation, retained)
        || retained.phase != TimelinePreparationPhase.INSTALLED
        || retained.lastCommittedTickId != -1L
        || !Objects.equals(retained.leaseTokenCorrelation, current.leaseTokenCorrelation())
        || !Objects.equals(retained.executorFence, current.executorFence())
        || !expectedMetaDigest.equals(retained.redisMetaDigest)) {
      throw unavailable();
    }
  }

  static CanonicalGameplayRegionRuntimeStatus toStatus(Record row) {
    String worldSourceKind = row.get("world_source_kind", String.class);
    UUID captureId = row.get("capture_id", UUID.class);
    String graphSha256 = row.get("graph_sha256", String.class);
    if (RUN_OWNED_FIXTURE_SOURCE_KIND.equals(worldSourceKind)) {
      if (captureId != null || graphSha256 != null) throw unavailable();
    } else if (!HUMAN_CAPTURE_SOURCE_KIND.equals(worldSourceKind)
        || captureId == null
        || graphSha256 == null) {
      throw unavailable();
    }
    return new CanonicalGameplayRegionRuntimeStatus(
        row.get("tenant_id", UUID.class),
        row.get("game_instance_id", UUID.class),
        row.get("canonical_region_id", UUID.class),
        row.get("region_id", UUID.class),
        row.get("tenant_region_tag", String.class),
        row.get("lifecycle_epoch", Long.class),
        row.get("lifecycle_row_version", Long.class),
        WorldCanonicalInstanceLifecycleEvidence.Request.fromStored(
            row.get("lifecycle_request_bytes", byte[].class)),
        captureId,
        graphSha256,
        row.get("preparation_input_digest", String.class),
        row.get("region_epoch", Long.class),
        BigInteger.valueOf(row.get("executor_fence", Long.class)),
        row.get("lease_token_correlation", String.class),
        row.get("owner_service", String.class),
        row.get("owner_instance_id", String.class),
        Boolean.TRUE.equals(row.get("paused", Boolean.class)),
        row.get("last_committed_tick_batch_id", String.class),
        row.get("last_committed_tick_id", Long.class),
        row.get("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
  }

  private static boolean matchesSource(CanonicalGameplayRegionRuntimeStatus status, Source source) {
    return status.tenantId().equals(source.tenantId())
        && status.gameInstanceId().equals(source.gameInstanceId())
        && status.canonicalRegionId().equals(source.canonicalRegionId())
        && status.regionId().equals(source.regionId())
        && status.lifecycleEpoch() == source.lifecycleEpoch()
        && status.lifecycleRowVersion() == source.lifecycleRowVersion()
        && sameLifecycleRequestExceptReadRequestId(
            status.lifecycleRequest(), source.lifecycleRequest())
        && Objects.equals(status.captureId(), source.captureId())
        && Objects.equals(status.graphSha256(), source.graphSha256())
        && status.preparationInputDigest().equals(source.preparationInputDigest());
  }

  static boolean sameRegionSource(Source expected, Source actual) {
    return expected.worldSourceKind().equals(actual.worldSourceKind())
        && expected.tenantId().equals(actual.tenantId())
        && expected.gameInstanceId().equals(actual.gameInstanceId())
        && expected.canonicalRegionId().equals(actual.canonicalRegionId())
        && expected.regionId().equals(actual.regionId())
        && expected.lifecycleEpoch() == actual.lifecycleEpoch()
        && expected.lifecycleRowVersion() == actual.lifecycleRowVersion()
        && sameLifecycleRequestExceptReadRequestId(
            expected.lifecycleRequest(), actual.lifecycleRequest())
        && Objects.equals(expected.captureId(), actual.captureId())
        && Objects.equals(expected.graphSha256(), actual.graphSha256())
        && expected.preparationInputDigest().equals(actual.preparationInputDigest());
  }

  static boolean sameLifecycleRequestExceptReadRequestId(
      WorldCanonicalInstanceLifecycleEvidence.Request expected,
      WorldCanonicalInstanceLifecycleEvidence.Request actual) {
    return expected.schemaVersion() == actual.schemaVersion()
        && expected.targetNamespace().equals(actual.targetNamespace())
        && expected.canonicalTenantId().equals(actual.canonicalTenantId())
        && expected.worldSlug().equals(actual.worldSlug())
        && expected.canonicalGameInstanceId().equals(actual.canonicalGameInstanceId())
        && expected.playableStateNamespaceId().equals(actual.playableStateNamespaceId())
        && expected.playableStateScope().equals(actual.playableStateScope())
        && expected.publicProduction() == actual.publicProduction()
        && expected.controlPlaneRequestId().equals(actual.controlPlaneRequestId())
        && expected.canonicalVersionId().equals(actual.canonicalVersionId())
        && expected
            .expectedDescriptorRequestDigest()
            .equals(actual.expectedDescriptorRequestDigest())
        && expected.expectedDescriptorResultDigest().equals(actual.expectedDescriptorResultDigest())
        && expected
            .expectedReleaseAttestationDigest()
            .equals(actual.expectedReleaseAttestationDigest());
  }

  private static boolean matchesLeaseGeneration(
      CanonicalGameplayRegionRuntimeStatus status,
      long regionEpoch,
      String leaseTokenCorrelation,
      String ownerService,
      String ownerInstanceId) {
    return status.regionEpoch() == regionEpoch
        && status.leaseTokenCorrelation().equals(leaseTokenCorrelation)
        && status.ownerService().equals(ownerService)
        && status.ownerInstanceId().equals(ownerInstanceId);
  }

  private static LocalDateTime localDateTime(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static void requireDigest(String value) {
    if (value == null || !value.matches("[0-9a-f]{64}")) throw unavailable();
  }

  private static void requirePrefixedDigest(String value) {
    if (value == null || !value.matches("sha256:[0-9a-f]{64}")) throw unavailable();
  }

  private static void requireText(String value) {
    if (value == null || value.isBlank() || !value.equals(value.trim())) throw unavailable();
  }

  private static void requireNoAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable();
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Canonical Game Session region ownership is unavailable");
  }

  private static IllegalStateException unavailable(Throwable cause) {
    return new IllegalStateException(
        "Canonical Game Session region ownership is unavailable", cause);
  }

  /** Internal cause of the unchanged unavailable error for an existing-owner replacement. */
  static final class ExistingOwnerReplacementRefused extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private ExistingOwnerReplacementRefused() {
      super("Canonical Game Session region ownership is unavailable");
    }
  }

  /** Typed so an absent run-owned fixture capture binds as a SQL NULL uuid. */
  static org.jooq.Param<UUID> captureParam(UUID captureId) {
    return DSL.val(captureId, org.jooq.impl.SQLDataType.UUID);
  }

  /** Typed so an absent run-owned fixture graph digest binds as a SQL NULL varchar. */
  static org.jooq.Param<String> graphParam(String graphSha256) {
    return DSL.val(graphSha256, org.jooq.impl.SQLDataType.VARCHAR);
  }

  /**
   * Fresh authenticated World assignment supplied by the closed resolver, never caller fields. A
   * run-owned fixture source (pre-v1 gate waiver) has neither a capture id nor a graph digest; its
   * lifecycle request carries the fixture provenance digest instead.
   */
  record Source(
      UUID tenantId,
      UUID gameInstanceId,
      UUID canonicalRegionId,
      UUID regionId,
      long lifecycleEpoch,
      long lifecycleRowVersion,
      WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest,
      UUID captureId,
      String graphSha256,
      String preparationInputDigest,
      String worldSourceKind) {
    Source(
        UUID tenantId,
        UUID gameInstanceId,
        UUID canonicalRegionId,
        UUID regionId,
        long lifecycleEpoch,
        long lifecycleRowVersion,
        WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest,
        UUID captureId,
        String graphSha256,
        String preparationInputDigest) {
      this(
          tenantId,
          gameInstanceId,
          canonicalRegionId,
          regionId,
          lifecycleEpoch,
          lifecycleRowVersion,
          lifecycleRequest,
          captureId,
          graphSha256,
          preparationInputDigest,
          HUMAN_CAPTURE_SOURCE_KIND);
    }

    Source {
      Objects.requireNonNull(tenantId, "tenantId");
      Objects.requireNonNull(gameInstanceId, "gameInstanceId");
      Objects.requireNonNull(canonicalRegionId, "canonicalRegionId");
      Objects.requireNonNull(regionId, "regionId");
      Objects.requireNonNull(lifecycleRequest, "lifecycleRequest");
      requireNonNil(canonicalRegionId);
      if (RUN_OWNED_FIXTURE_SOURCE_KIND.equals(worldSourceKind)) {
        if (captureId != null || graphSha256 != null) throw unavailable();
      } else if (!HUMAN_CAPTURE_SOURCE_KIND.equals(worldSourceKind)
          || captureId == null
          || graphSha256 == null) {
        throw unavailable();
      }
      if (captureId != null) requireNonNil(captureId);
      CanonicalGameplayRegionRedisKeys.tenantRegionTag(tenantId, gameInstanceId, regionId);
      if (!tenantId.equals(lifecycleRequest.canonicalTenantId())
          || !gameInstanceId.equals(lifecycleRequest.canonicalGameInstanceId())) {
        throw unavailable();
      }
      if (graphSha256 != null) requireDigest(graphSha256);
      requirePrefixedDigest(preparationInputDigest);
      if (lifecycleEpoch <= 0L || lifecycleRowVersion < 0L) throw unavailable();
    }

    boolean runOwnedFixture() {
      return RUN_OWNED_FIXTURE_SOURCE_KIND.equals(worldSourceKind);
    }
  }

  private static void requireNonNil(UUID value) {
    if (value.equals(new UUID(0L, 0L))) throw unavailable();
  }

  private static UUID canonicalNonNilUuid(String value) {
    try {
      UUID parsed = UUID.fromString(value);
      if (!parsed.toString().equals(value) || parsed.equals(new UUID(0L, 0L))) {
        throw unavailable();
      }
      return parsed;
    } catch (RuntimeException malformed) {
      throw unavailable(malformed);
    }
  }

  static final class TimelinePreparation {
    private final UUID operationId;
    private final UUID transitionId;
    private final UUID accountId;
    private final UUID tenantId;
    private final UUID playableStateNamespaceId;
    private final UUID characterId;
    private final String playableStateScope;
    private final UUID gameInstanceId;
    private final long runtimeGameInstanceId;
    private final byte[] bindingRef;
    private final String sessionId;
    private final BigInteger bindingGeneration;
    private final ActorOrigin actorOrigin;
    private final UUID canonicalRegionId;
    private final UUID regionId;
    private final String tenantRegionTag;
    private final Source source;
    private final String worldSourceDigest;
    private final String preparationDigest;
    private final byte[] incarnationScopeBytes;
    private final byte[] incarnationSourceBytes;
    private final byte[] incarnationQualificationBytes;
    private final String incarnationDigest;
    private final String timelinePreimageState;
    private final String absenceProofDigest;
    private final long regionEpoch;
    private final long lastCommittedTickId;
    private final TimelinePreparationPhase phase;
    private final UUID initializationClaimGeneration;
    private final String leaseTokenCorrelation;
    private final BigInteger executorFence;
    private final String redisMetaDigest;
    private final Instant updatedAt;

    private TimelinePreparation(
        UUID operationId,
        UUID transitionId,
        UUID accountId,
        UUID tenantId,
        UUID playableStateNamespaceId,
        UUID characterId,
        String playableStateScope,
        UUID gameInstanceId,
        long runtimeGameInstanceId,
        byte[] bindingRef,
        String sessionId,
        BigInteger bindingGeneration,
        ActorOrigin actorOrigin,
        UUID canonicalRegionId,
        UUID regionId,
        String tenantRegionTag,
        Source source,
        String worldSourceDigest,
        String preparationDigest,
        byte[] incarnationScopeBytes,
        byte[] incarnationSourceBytes,
        byte[] incarnationQualificationBytes,
        String incarnationDigest,
        String timelinePreimageState,
        String absenceProofDigest,
        long regionEpoch,
        long lastCommittedTickId,
        TimelinePreparationPhase phase,
        UUID initializationClaimGeneration,
        String leaseTokenCorrelation,
        BigInteger executorFence,
        String redisMetaDigest,
        Instant updatedAt) {
      this.operationId = Objects.requireNonNull(operationId, "operationId");
      this.transitionId = Objects.requireNonNull(transitionId, "transitionId");
      this.accountId = Objects.requireNonNull(accountId, "accountId");
      this.tenantId = Objects.requireNonNull(tenantId, "tenantId");
      this.playableStateNamespaceId =
          Objects.requireNonNull(playableStateNamespaceId, "playableStateNamespaceId");
      this.characterId = Objects.requireNonNull(characterId, "characterId");
      this.playableStateScope = Objects.requireNonNull(playableStateScope, "playableStateScope");
      this.gameInstanceId = Objects.requireNonNull(gameInstanceId, "gameInstanceId");
      this.runtimeGameInstanceId = runtimeGameInstanceId;
      this.bindingRef = Objects.requireNonNull(bindingRef, "bindingRef").clone();
      this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
      this.bindingGeneration = Objects.requireNonNull(bindingGeneration, "bindingGeneration");
      this.actorOrigin = Objects.requireNonNull(actorOrigin, "actorOrigin");
      this.canonicalRegionId = Objects.requireNonNull(canonicalRegionId, "canonicalRegionId");
      this.regionId = Objects.requireNonNull(regionId, "regionId");
      this.tenantRegionTag = Objects.requireNonNull(tenantRegionTag, "tenantRegionTag");
      this.source = Objects.requireNonNull(source, "source");
      this.worldSourceDigest = Objects.requireNonNull(worldSourceDigest, "worldSourceDigest");
      this.preparationDigest = Objects.requireNonNull(preparationDigest, "preparationDigest");
      this.incarnationScopeBytes =
          Objects.requireNonNull(incarnationScopeBytes, "incarnationScopeBytes").clone();
      this.incarnationSourceBytes =
          Objects.requireNonNull(incarnationSourceBytes, "incarnationSourceBytes").clone();
      this.incarnationQualificationBytes =
          Objects.requireNonNull(incarnationQualificationBytes, "incarnationQualificationBytes")
              .clone();
      this.incarnationDigest = Objects.requireNonNull(incarnationDigest, "incarnationDigest");
      this.timelinePreimageState =
          Objects.requireNonNull(timelinePreimageState, "timelinePreimageState");
      this.absenceProofDigest = Objects.requireNonNull(absenceProofDigest, "absenceProofDigest");
      if (!incarnationDigest.equals(
              CanonicalGameplayRegionIncarnationSource.digestBytes(this.incarnationSourceBytes))
          || this.incarnationQualificationBytes.length == 0
          || this.incarnationQualificationBytes.length > 8192
          || !timelinePreimageState.equals("ABSENT") && !timelinePreimageState.equals("STARTED")
          || !absenceProofDigest.matches("[0-9a-f]{64}")) {
        throw unavailable();
      }
      this.regionEpoch = regionEpoch;
      this.lastCommittedTickId = lastCommittedTickId;
      this.phase = Objects.requireNonNull(phase, "phase");
      this.initializationClaimGeneration = initializationClaimGeneration;
      this.leaseTokenCorrelation = leaseTokenCorrelation;
      this.executorFence = executorFence;
      this.redisMetaDigest = redisMetaDigest;
      this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
    }

    UUID operationId() {
      return operationId;
    }

    UUID transitionId() {
      return transitionId;
    }

    Source source() {
      return source;
    }

    String tenantRegionTag() {
      return tenantRegionTag;
    }

    String sourceDigest() {
      return preparationDigest;
    }

    long regionEpoch() {
      return regionEpoch;
    }

    String redisMetaDigest() {
      return redisMetaDigest;
    }

    long lastCommittedTickId() {
      return lastCommittedTickId;
    }

    TimelinePreparationPhase phase() {
      return phase;
    }

    boolean hasInitializationClaimGeneration() {
      return initializationClaimGeneration != null
          && !initializationClaimGeneration.equals(new UUID(0L, 0L));
    }

    String leaseTokenCorrelation() {
      return leaseTokenCorrelation;
    }

    BigInteger executorFence() {
      return executorFence;
    }

    boolean matchesIncarnation(CanonicalGameplayRegionIncarnationSource.StableEvidence current) {
      return current != null
          && Arrays.equals(incarnationScopeBytes, current.scopeBytes())
          && Arrays.equals(incarnationSourceBytes, current.stableCanonicalBytes())
          && Arrays.equals(
              incarnationQualificationBytes,
              current.timelineInitializationQualification().canonicalBytes())
          && incarnationDigest.equals(current.digest());
    }

    String absenceProofDigest() {
      return absenceProofDigest;
    }
  }

  static final class InitialInitializationPermit {
    private final UUID operationId;
    private final String sourceDigest;
    private final UUID generation = UUID.randomUUID();
    private final AtomicBoolean dispatched = new AtomicBoolean();

    boolean consumeDispatch() {
      return dispatched.compareAndSet(false, true);
    }

    private InitialInitializationPermit(UUID operationId, String sourceDigest) {
      this.operationId = Objects.requireNonNull(operationId, "operationId");
      this.sourceDigest = Objects.requireNonNull(sourceDigest, "sourceDigest");
    }

    UUID operationId() {
      return operationId;
    }

    UUID generation() {
      return generation;
    }

    String sourceDigest() {
      return sourceDigest;
    }
  }

  enum TimelinePreparationPhase {
    PREPARED,
    INITIALIZING,
    REDIS_INITIALIZED,
    INSTALLED,
    /** Another start took its place before it got an owner. */
    SUPERSEDED
  }
}
