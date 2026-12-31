package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.BindableService;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.event.command.CommandListener;
import io.lettuce.core.event.command.CommandStartedEvent;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.RedisCommand;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceResponse;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAccountMemberAcknowledgement;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionAbortSource;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingRegionBridgeObligation;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionRequest;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayLegacyMigrationReadback;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayLegacyMigrationSourceSnapshot;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayLegacyMigrationSourceSnapshot.Family;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayLegacyMigrationStorageIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalIssuerReservationFenceEvidence;
import net.firedevops.firemud.gamesession.client.CanonicalPlayerCreatedRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountMemberRepairRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionBindingBridgeRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * Test-only wrapper for the package-private Game Session region owners. It starts from an actual
 * current World/Entity source and the actual SQL transition repository; only the upstream Account
 * lease carrier, issuer reservation, and stable Redis incarnation are controlled test evidence.
 */
public final class CanonicalGameplayRegionOwnerCompositionFixture {
  private static final String REDIS_PRINCIPAL = "gamesession_coord_app";
  private static final String REDIS_PASSWORD = UUID.randomUUID().toString();
  private static final String REGION_ATTESTATION = "controlled-region-owner-composition";

  private CanonicalGameplayRegionOwnerCompositionFixture() {}

  /**
   * Attaches actual region ownership to an already installed original candidate. Upstream World and
   * Entity clients remain caller-owned; this path creates no alternate transition or ACK.
   */
  static ExistingBinding installExistingOriginalCandidate(
      DSLContext dsl,
      RedisClient coordinationRedis,
      RedisURI coordinationUri,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient) {
    var runtimeIdentity =
        new RuntimeIdentity(
            "game-session-service",
            "game-session.worker-a",
            "localhost",
            Instant.now(),
            "test",
            "test",
            "controlled-test-image");
    var owner =
        CanonicalGameplayRegionBindingBridgeOwnerFactory.compose(
            dsl,
            coordinationRedis,
            coordinationUri,
            RedisScriptCatalog.fromContributions(
                List.of(
                    new CanonicalGameplayRegionLeaseRedisScriptContribution(),
                    new CanonicalGameplayRegionBindingBridgeRedisScriptContribution())),
            new ControlledStableIncarnationSource(),
            worldRegionResolver,
            entityReferenceClient,
            runtimeIdentity,
            Duration.ofSeconds(30),
            Clock.systemUTC());
    var installation = owner.installForTransition(transitionId, worldRequest);
    var acknowledgement = owner.bridge(installation);
    return new ExistingBinding(owner, installation, acknowledgement);
  }

  /** Installs another retained candidate through the exact existing region grant and owner. */
  static ExistingBinding installAdditionalOriginalCandidate(
      ExistingBinding existing,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest) {
    var installation =
        existing.owner().installForTransition(existing.installation(), transitionId, worldRequest);
    var acknowledgement = existing.owner().bridge(installation);
    return new ExistingBinding(existing.owner(), installation, acknowledgement);
  }

  record ExistingBinding(
      CanonicalGameplayRegionBindingBridgeOwner owner,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      CanonicalGameplayBindingInventoryRepository.RegionBridgeAcknowledgement acknowledgement) {}

  /**
   * Native acquire, install, and revalidation with controlled placement and incarnation. The
   * supplied coordinator may also use controlled transfer observations.
   */
  static CanonicalGameplayRegionLeaseOwner.Installation handoffExistingOriginal(
      DSLContext dsl,
      RedisClient coordinationRedis,
      RedisURI coordinationUri,
      RedisScriptCatalog catalog,
      CanonicalGameplayRegionLeaseOwner.Installation original,
      CanonicalInitialPlayerLocationRegionResolver resolver,
      CanonicalGameplayRegionOwnerTransferCoordinator transfer,
      long deadline) {
    return handoffExistingOriginal(
        dsl,
        coordinationRedis,
        coordinationUri,
        catalog,
        original,
        resolver,
        new ControlledStableIncarnationSource(),
        transfer,
        deadline);
  }

  static CanonicalGameplayRegionLeaseOwner.Installation handoffExistingOriginal(
      DSLContext dsl,
      RedisClient coordinationRedis,
      RedisURI coordinationUri,
      RedisScriptCatalog catalog,
      CanonicalGameplayRegionLeaseOwner.Installation original,
      CanonicalInitialPlayerLocationRegionResolver resolver,
      CanonicalGameplayRegionOwnerTransferCoordinator transfer,
      long deadline,
      Clock clock) {
    return handoffExistingOriginal(
        dsl,
        coordinationRedis,
        coordinationUri,
        catalog,
        original,
        resolver,
        new ControlledStableIncarnationSource(),
        transfer,
        deadline,
        clock);
  }

  /** Rechecks the same explicit current incarnation source used by the original installation. */
  static CanonicalGameplayRegionLeaseOwner.Installation handoffExistingOriginal(
      DSLContext dsl,
      RedisClient coordinationRedis,
      RedisURI coordinationUri,
      RedisScriptCatalog catalog,
      CanonicalGameplayRegionLeaseOwner.Installation original,
      CanonicalInitialPlayerLocationRegionResolver resolver,
      CanonicalGameplayRegionIncarnationSource incarnationSource,
      CanonicalGameplayRegionOwnerTransferCoordinator transfer,
      long deadline) {
    return handoffExistingOriginal(
        dsl,
        coordinationRedis,
        coordinationUri,
        catalog,
        original,
        resolver,
        incarnationSource,
        transfer,
        deadline,
        Clock.systemUTC());
  }

  static CanonicalGameplayRegionLeaseOwner.Installation handoffExistingOriginal(
      DSLContext dsl,
      RedisClient coordinationRedis,
      RedisURI coordinationUri,
      RedisScriptCatalog catalog,
      CanonicalGameplayRegionLeaseOwner.Installation original,
      CanonicalInitialPlayerLocationRegionResolver resolver,
      CanonicalGameplayRegionIncarnationSource incarnationSource,
      CanonicalGameplayRegionOwnerTransferCoordinator transfer,
      long deadline,
      Clock clock) {
    var identity =
        new RuntimeIdentity(
            "game-session-service",
            "final-owner-handoff",
            "localhost",
            clock.instant(),
            "test",
            "test",
            "controlled-test-image");
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            dsl,
            coordinationRedis,
            coordinationUri,
            catalog,
            incarnationSource,
            resolver,
            identity,
            Duration.ofSeconds(30),
            clock);
    return successor.installForTransition(
        null, original.transitionId, original.worldRequest, transfer, deadline);
  }

  /**
   * Creates one real first-NEW provisional candidate from the exact placement selector, installs
   * the first region timeline and SQL fence, then retries the same binding bridge as a lost reply.
   */
  public static Proof installAndBridge(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient)
      throws Exception {
    return installAndBridgeInternal(
            dsl,
            redisHost,
            redisPort,
            worldRequest,
            currentTarget,
            worldRegionResolver,
            entityReferenceClient,
            null)
        .first();
  }

  /**
   * Physical SQL fixture for the current receiving-parent migration frontier V1050.5. Owner SQL and
   * bindings are frozen from parent 6c97bfe4742654480fc8b1d81867968e358a7634; the schema is
   * installed from the current receiving migration files, not an archived candidate checksum set.
   * Replays RuntimeStatusRepository.prepareInitialTimeline,
   * beginInitialTimeline/updatePreparationAfterRedis and BindingInventoryRepository's
   * writePreparedBridge/writeRevisionRows/bumpInventoryClock SQL and original bindings.
   *
   * <p>The transition/launch and authenticated controlled Entity/World reads use existing owners.
   * Redis absence, initialization and the lease grant are controlled outcomes here: this fixture
   * proves historical PostgreSQL retention/refusal, not Redis ACK or end-to-end source
   * qualification. A materialized REQUIRED bridge is the parent's pre-Redis-ACK state; no ACK is
   * invented.
   */
  static UUID installHistoricalMaterializedRequiredBridge(
      DSLContext dsl,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient) {
    requireExactCurrentTarget(worldRequest, currentTarget);
    var resolved = worldRegionResolver.resolve(worldRequest);
    UUID transitionId = UUID.randomUUID();
    var identity =
        new CanonicalGameplayBindingIdentity(
            UUID.fromString(worldRequest.getCanonicalAccountUuid()),
            currentTarget.canonicalTenantId(),
            currentTarget.playableStateNamespaceId(),
            UUID.fromString(worldRequest.getCharacterUuid()),
            currentTarget.playableStateScope(),
            currentTarget.canonicalGameInstanceId(),
            currentTarget.gameInstanceId(),
            UUID.randomUUID().toString(),
            resolved.operationalRegionId(),
            BigInteger.ONE,
            GameSessionAccountDelegationProfile.ISSUER,
            BigInteger.ONE,
            BigInteger.ONE,
            BigInteger.ONE,
            BigInteger.valueOf(64));
    var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
    establishActualLegacyDisposition(dsl);
    var prepared =
        inventory.prepare(
            new CanonicalGameplayBindingTransitionRequest(
                transitionId,
                UUID.randomUUID(),
                identity,
                new CanonicalIssuerReservationFenceEvidence(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    BigInteger.ONE,
                    BigInteger.ONE,
                    BigInteger.ONE),
                null,
                null));
    var lease = controlledNewBindingLease(identity, currentTarget, prepared.bindingGeneration());
    inventory.markProvisional(
        inventory.readProvisionalCasEvidence(transitionId),
        new CanonicalGameplayAdmissionDecision(
            transitionId, lease, identity, prepared.bindingGeneration(), null, currentTarget));
    var evidence = inventory.readProvisionalCasEvidence(transitionId);
    var reference = entityReferenceClient.read(preseededEntityRequest(worldRequest));
    String parentEntityReferenceDigest = historicalParentEntityReferenceDigest(reference);
    // Compare current compatibility separately; historical storage always uses the frozen value.
    if (!parentEntityReferenceDigest.equals(
        CanonicalGameplayRegionBindingBridgeProofs.entityReferenceDigest(reference))) {
      throw new IllegalStateException(
          "Current Entity reference digest differs from the frozen parent");
    }
    var assignment = resolved.lifecycleAssignment();
    var source =
        new CanonicalGameplayRegionRuntimeStatusRepository.Source(
            identity.tenantId(),
            identity.gameInstanceId(),
            resolved.canonicalRegionInstanceId(),
            resolved.operationalRegionId(),
            assignment.lifecycleEpoch(),
            assignment.lifecycleRowVersion(),
            assignment.request(),
            assignment.captureId(),
            assignment.graphSha256(),
            assignment.preparationInputDigest());
    var incarnation =
        controlledStableIncarnation(
            CanonicalGameplayRegionIncarnationSource.RegionScope.from(source));
    String tag =
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(
            identity.tenantId(), identity.gameInstanceId(), identity.regionId());
    String worldDigest =
        CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(worldRequest, resolved);
    String absenceDigest = "a".repeat(64); // Controlled absence outcome, never an owner capability.
    String preparationDigest =
        CanonicalGameplayRegionBindingBridgeProofs.timelinePreparationDigest(
            evidence, worldRequest, resolved, source, worldDigest, incarnation, absenceDigest);
    UUID initializationId = UUID.randomUUID();
    Instant now = Instant.now();
    dsl.execute(
        """
        INSERT INTO game_session_region_timeline_preparation
        (initialization_operation_id, transition_id, account_id, tenant_id,
         playable_state_namespace_id, character_id, playable_state_scope,
         game_instance_id, runtime_game_instance_id, binding_ref, session_id,
         binding_generation, canonical_region_id, region_id, tenant_region_tag,
         lifecycle_epoch, lifecycle_row_version, capture_id, lifecycle_request_bytes,
         graph_sha256, preparation_input_digest, assignment_uuid, assignment_intent_digest,
         world_source_digest, preparation_digest, stable_incarnation_scope_bytes,
         stable_incarnation_source_bytes, stable_incarnation_qualification_bytes,
         stable_incarnation_digest, timeline_preimage_state, timeline_absence_proof_digest,
         region_epoch, last_committed_tick_id, phase, created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                'ABSENT', ?, 1, -1, 'PREPARED', ?, ?)
        """,
        initializationId,
        transitionId,
        identity.accountId(),
        identity.tenantId(),
        identity.playableStateNamespaceId(),
        identity.characterId(),
        identity.playableStateScope(),
        identity.gameInstanceId(),
        identity.runtimeGameInstanceId(),
        evidence.candidate().bindingRef().bytes(),
        identity.sessionId(),
        new BigDecimal(evidence.candidate().bindingGeneration()),
        source.canonicalRegionId(),
        source.regionId(),
        tag,
        source.lifecycleEpoch(),
        source.lifecycleRowVersion(),
        source.captureId(),
        source.lifecycleRequest().canonicalBytes(),
        source.graphSha256(),
        source.preparationInputDigest(),
        UUID.fromString(worldRequest.getAssignmentUuid()),
        worldRequest.getAssignmentIntentDigest(),
        worldDigest,
        preparationDigest,
        incarnation.scopeBytes(),
        incarnation.stableCanonicalBytes(),
        incarnation.timelineInitializationQualification().canonicalBytes(),
        incarnation.digest(),
        absenceDigest,
        java.sql.Timestamp.from(now),
        java.sql.Timestamp.from(now));
    historicalRequireOne(
        dsl.execute(
            "UPDATE game_session_region_timeline_preparation SET phase = 'INITIALIZING', updated_at = ?"
                + " WHERE initialization_operation_id = ? AND phase = 'PREPARED'",
            java.sql.Timestamp.from(now),
            initializationId));
    String grantCorrelation = "b".repeat(64); // Controlled successful initialization/grant.
    String metaDigest =
        CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
            tag, initializationId, preparationDigest);
    historicalRequireOne(
        dsl.execute(
            "UPDATE game_session_region_timeline_preparation SET phase = ?, lease_token_correlation = ?,"
                + " executor_fence = ?, redis_meta_digest = ?, updated_at = ? WHERE initialization_operation_id = ?",
            "REDIS_INITIALIZED",
            grantCorrelation,
            null,
            metaDigest,
            java.sql.Timestamp.from(now),
            initializationId));
    long executorFence = installHistoricalRegionOwner(dsl, source, tag, grantCorrelation, now);
    historicalRequireOne(
        dsl.execute(
            "UPDATE game_session_region_timeline_preparation SET phase = ?, lease_token_correlation = ?,"
                + " executor_fence = ?, redis_meta_digest = ?, updated_at = ? WHERE initialization_operation_id = ?",
            "INSTALLED",
            grantCorrelation,
            executorFence,
            metaDigest,
            java.sql.Timestamp.from(now),
            initializationId));
    dsl.transaction(configuration -> {
      var transaction = DSL.using(configuration);
      BigInteger revision =
          CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(transaction);
      BigInteger next = revision.add(BigInteger.ONE);
      BigInteger prior = evidence.transition().inventoryRevision();
      historicalWriteRegionRevisionRows(transaction, evidence, prior, next);
      historicalRequireOne(
          transaction.execute(
              """
              UPDATE game_session_canonical_binding_region_bridge_obligation
              SET bridge_operation_id = ?, bridge_preimage_state = 'ABSENT', runtime_entity_id = ?,
                  entity_projection_generation = ?, entity_projection_fence = ?, entity_workload_namespace = ?,
                  assignment_uuid = ?, assignment_intent_digest = ?, entity_reference_digest = ?,
                  world_source_digest = ?, canonical_region_id = ?, world_lifecycle_epoch = ?,
                  world_lifecycle_row_version = ?, world_capture_id = ?, world_graph_sha256 = ?,
                  world_preparation_input_digest = ?, executor_fence = ?, lease_token_correlation = ?, inventory_revision = ?
              WHERE transition_id = ? AND bridge_operation_id IS NULL AND inventory_revision = ?
              """,
              UUID.randomUUID(),
              reference.runtimeEntityId().value(),
              reference.projectionGeneration(),
              reference.projectionFence(),
              reference.workloadNamespace(),
              UUID.fromString(worldRequest.getAssignmentUuid()),
              worldRequest.getAssignmentIntentDigest(),
              parentEntityReferenceDigest,
              worldDigest,
              source.canonicalRegionId(),
              source.lifecycleEpoch(),
              source.lifecycleRowVersion(),
              source.captureId(),
              source.graphSha256(),
              source.preparationInputDigest(),
              BigDecimal.valueOf(executorFence),
              grantCorrelation,
              new BigDecimal(next),
              transitionId,
              new BigDecimal(prior)));
      historicalRequireOne(
          transaction.execute(
              "UPDATE game_session_canonical_binding_inventory_clock SET inventory_revision = ?"
                  + " WHERE singleton_id = 1 AND inventory_revision = ?",
              new BigDecimal(next),
              new BigDecimal(revision)));
    });
    return transitionId;
  }

  /**
   * Frozen from CanonicalGameplayRegionBindingBridgeProofs.entityReferenceDigest and sha256 at
   * parent 6c97bfe4742654480fc8b1d81867968e358a7634. Reconstruct the original response explicitly;
   * neither the current digest helper nor the reference's current evidence byte codec defines
   * historical row contents.
   */
  private static String historicalParentEntityReferenceDigest(
      CanonicalPreseededActorRuntimeReferenceClient.RuntimeActorReference reference) {
    var response =
        ReadPreseededActorRuntimeReferenceResponse.newBuilder()
            .setSchemaVersion(1)
            .setAssignmentUuid(reference.assignmentUuid().toString())
            .setCanonicalAccountUuid(reference.canonicalAccountUuid().toString())
            .setCharacterUuid(reference.characterUuid().toString())
            .setIntentDigest(reference.intentDigest())
            .setExpectedTarget(reference.target())
            .setPublishedOwnerProofDigest(reference.publishedOwnerProofDigest())
            .setRuntimeEntityId(reference.runtimeEntityId().value())
            .setProjectionGeneration(reference.projectionGeneration())
            .setProjectionFence(reference.projectionFence())
            .setCorePayload(reference.corePayload())
            .build();
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (byte[] part :
          new byte[][] {
            reference.workloadNamespace().getBytes(StandardCharsets.UTF_8), response.toByteArray()
          }) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(part.length).array());
        digest.update(part);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
  }

  private static void historicalWriteRegionRevisionRows(
      DSLContext transaction,
      net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingProvisionalCasEvidence
          evidence,
      BigInteger prior,
      BigInteger next) {
    UUID transitionId = evidence.transition().transitionId();
    historicalRequireOne(
        transaction.execute(
            "UPDATE game_session_canonical_binding_transition SET inventory_revision = ? WHERE transition_id = ?"
                + " AND status = 'PROVISIONAL' AND inventory_revision = ?"
                + " AND candidate_binding_ref = ? AND candidate_binding_generation = ?",
            new BigDecimal(next),
            transitionId,
            new BigDecimal(prior),
            evidence.candidate().bindingRef().bytes(),
            new BigDecimal(evidence.candidate().bindingGeneration())));
    historicalRequireOne(
        transaction.execute(
            "UPDATE game_session_canonical_gameplay_binding_inventory SET inventory_revision = ?"
                + " WHERE binding_ref = ? AND transition_id = ? AND lifecycle = 'PROVISIONAL'"
                + " AND binding_generation = ? AND inventory_revision = ?",
            new BigDecimal(next),
            evidence.candidate().bindingRef().bytes(),
            transitionId,
            new BigDecimal(evidence.candidate().bindingGeneration()),
            new BigDecimal(prior)));
    historicalRequireOne(
        transaction.execute(
            "UPDATE game_session_canonical_binding_account_index_obligation SET inventory_revision = ?"
                + " WHERE transition_id = ? AND inventory_revision = ?",
            new BigDecimal(next),
            transitionId,
            new BigDecimal(prior)));
    historicalRequireOne(
        transaction.execute(
            "UPDATE game_session_canonical_binding_issuer_index_obligation SET inventory_revision = ?"
                + " WHERE transition_id = ? AND inventory_revision = ?",
            new BigDecimal(next),
            transitionId,
            new BigDecimal(prior)));
    historicalRequireOne(
        transaction.execute(
            "UPDATE game_session_canonical_issuer_partition_reservation SET inventory_revision = ?"
                + " WHERE reservation_id = ? AND transition_id = ? AND lifecycle = 'RESERVED' AND inventory_revision = ?",
            new BigDecimal(next),
            evidence.candidateReservation().reservationId(),
            transitionId,
            new BigDecimal(prior)));
  }

  /** Installs the first owner using the V1050.6 table shape and exact predecessor sequence. */
  private static long installHistoricalRegionOwner(
      DSLContext dsl,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      String tag,
      String grantCorrelation,
      Instant now) {
    return dsl.transactionResult(configuration -> {
      DSLContext transaction = DSL.using(configuration);
      long executorFence =
          transaction
              .fetchSingle("SELECT nextval('game_session_region_executor_fence_seq')")
              .get(0, Long.class);
      Long installedFence =
          transaction
              .fetchSingle(
                  """
                  INSERT INTO game_session_region_runtime_status
                    (tenant_id, game_instance_id, canonical_region_id, region_id,
                     tenant_region_tag, lifecycle_epoch, lifecycle_row_version, capture_id,
                     lifecycle_request_bytes, graph_sha256, preparation_input_digest,
                     region_epoch, executor_fence, lease_token_correlation, owner_service,
                     owner_instance_id, paused, last_committed_tick_id, updated_at)
                  VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, false, -1, ?)
                  RETURNING executor_fence
                  """,
                  source.tenantId(),
                  source.gameInstanceId(),
                  source.canonicalRegionId(),
                  source.regionId(),
                  tag,
                  source.lifecycleEpoch(),
                  source.lifecycleRowVersion(),
                  source.captureId(),
                  source.lifecycleRequest().canonicalBytes(),
                  source.graphSha256(),
                  source.preparationInputDigest(),
                  executorFence,
                  grantCorrelation,
                  "game-session-service",
                  "historical-sql-fixture",
                  java.time.LocalDateTime.ofInstant(now, java.time.ZoneOffset.UTC))
              .get(0, Long.class);
      if (executorFence <= 0 || !Objects.equals(installedFence, executorFence)) {
        throw new IllegalStateException("Historical region owner SQL changed the exact fence");
      }
      return executorFence;
    });
  }

  private static void historicalRequireOne(int count) {
    if (count != 1)
      throw new IllegalStateException("Historical region owner SQL lost its exact row");
  }

  enum BridgeSqlPhase {
    PREPARE,
    ACKNOWLEDGE
  }

  @FunctionalInterface
  interface BridgeSqlPhaseRunner {
    <T> T run(BridgeSqlPhase phase, Supplier<T> action);
  }

  static Proof installAndBridgeWithSqlPhaseRunner(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      BridgeSqlPhaseRunner phaseRunner)
      throws Exception {
    return installAndBridgeInternal(
            dsl,
            redisHost,
            redisPort,
            worldRequest,
            currentTarget,
            worldRegionResolver,
            entityReferenceClient,
            null,
            null,
            null,
            null,
            Objects.requireNonNull(phaseRunner, "phaseRunner"))
        .first();
  }

  /**
   * Controlled World/Entity source proof for PLAYER_CREATED. The native SQL/Redis owner executes
   * unchanged; no World placement, activation, live hold, or production registration is
   * established.
   */
  static Proof installCreatedAndBridgeThenCheckSources(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      CanonicalPlayerCreatedRuntimeReferenceClient createdReferenceClient,
      java.util.function.Consumer<ExistingBinding> checkSources)
      throws Exception {
    return installAndBridgeInternal(
            dsl,
            redisHost,
            redisPort,
            worldRequest,
            currentTarget,
            worldRegionResolver,
            entityReferenceClient,
            null,
            null,
            createdReferenceClient,
            binding -> {
              try (var redis = RegionRedis.open(redisHost, redisPort)) {
                var before = createdBridgeState(dsl, redis, binding);
                var retry = binding.owner().bridge(binding.installation());
                if (!binding.acknowledgement().obligation().equals(retry.obligation())
                    || !before.equals(createdBridgeState(dsl, redis, binding))) {
                  throw new IllegalStateException(
                      "Created-origin exact retry changed SQL/Redis evidence");
                }
                checkSources.accept(binding);
                if (!before.equals(createdBridgeState(dsl, redis, binding))) {
                  throw new IllegalStateException(
                      "Rejected created-origin source changed SQL/Redis evidence");
                }
              }
            },
            null)
        .first();
  }

  private static List<Object> createdBridgeState(
      DSLContext dsl, RegionRedis redis, ExistingBinding binding) {
    var obligation = binding.acknowledgement().obligation();
    var physical =
        snapshotRegionBridgeRedisState(
            redis,
            dsl.fetchSingle(
                "SELECT * FROM game_session_canonical_binding_region_bridge_obligation"
                    + " WHERE transition_id = ?",
                obligation.transitionId()),
            obligation.runtimeEntityId());
    if (physical.leaseValue() == null
        || !physical
            .sessionBindingValue()
            .equals(
                Map.of(
                    "session_id", obligation.sessionId(),
                    "binding_generation", obligation.bindingGeneration().toString()))
        || !"1".equals(physical.metadata().get("region_epoch"))
        || !"-1".equals(physical.metadata().get("current_tick_id"))
        || !"APPLIED".equals(physical.metadata().get("current_tick_state"))) {
      throw new IllegalStateException("Created-origin native region binding/readback is absent");
    }
    return List.of(
        new CanonicalGameplayBindingInventoryRepository(dsl).readSnapshot(),
        snapshotRegionOwnerSqlState(
            dsl, obligation.tenantId(), obligation.gameInstanceId(), obligation.regionId()),
        physical);
  }

  /**
   * Refuses compatibility takeover after lease expiry without mutating owner or bridge evidence.
   */
  public static CompatibilityTakeoverProof installAndBridgeThenCompatibilityTakeoverRefuses(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient)
      throws Exception {
    var capture = new AtomicReference<CompatibilityTakeoverProof>();
    installAndBridgeInternal(
        dsl,
        redisHost,
        redisPort,
        worldRequest,
        currentTarget,
        worldRegionResolver,
        entityReferenceClient,
        null,
        capture);
    return Objects.requireNonNull(capture.get(), "compatibility takeover proof");
  }

  /**
   * Runs the physical region bridge first, then the actual Account-member repair owner and retry.
   */
  public static MemberRepairProof installAndBridgeThenRepairAccountMember(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient)
      throws Exception {
    Proof regionBridge =
        installAndBridge(
            dsl,
            redisHost,
            redisPort,
            worldRequest,
            currentTarget,
            worldRegionResolver,
            entityReferenceClient);
    return repairAccountMemberAfterRegionBridge(dsl, redisHost, redisPort, regionBridge);
  }

  private static MemberRepairProof repairAccountMemberAfterRegionBridge(
      DSLContext dsl, String redisHost, int redisPort, Proof regionBridge) {
    var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
    try (var redis = RegionRedis.openForMemberRepair(redisHost, redisPort)) {
      var catalog =
          RedisScriptCatalog.fromContributions(
              List.of(
                  new CanonicalGameplayRegionLeaseRedisScriptContribution(),
                  new CanonicalGameplayRegionBindingBridgeRedisScriptContribution(),
                  new CanonicalGameplayAccountMemberRepairRedisScriptContribution()));
      Record bridgeBefore =
          Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT * FROM game_session_canonical_binding_region_bridge_obligation"
                      + " WHERE transition_id = ?",
                  regionBridge.transitionId()),
              "persisted region bridge acknowledgement");
      BigInteger bridgeRevision =
          new BigInteger(Objects.requireNonNull(bridgeBefore.get("inventory_revision")).toString());
      String bridgeEvidenceBefore =
          dsl.fetchSingle(
                  "SELECT (to_jsonb(obligation) - 'inventory_revision')::text AS image"
                      + " FROM game_session_canonical_binding_region_bridge_obligation obligation"
                      + " WHERE transition_id = ?",
                  regionBridge.transitionId())
              .get("image", String.class);
      boolean originalAcknowledgementMatchesBridgeProof =
          "ACKNOWLEDGED".equals(bridgeBefore.get("status", String.class))
              && regionBridge
                  .bridgeOperationId()
                  .equals(bridgeBefore.get("bridge_operation_id", UUID.class))
              && regionBridge
                  .executorFence()
                  .equals(
                      new BigInteger(
                          Objects.requireNonNull(
                                  bridgeBefore.get("executor_fence"),
                                  "persisted region executor fence")
                              .toString()))
              && regionBridge
                  .redisReadbackDigest()
                  .equals(bridgeBefore.get("redis_readback_digest", String.class))
              && bridgeRevision.equals(regionBridge.acknowledgedInventoryRevision())
              && regionBridge
                  .acknowledgedAt()
                  .truncatedTo(ChronoUnit.MICROS)
                  .equals(
                      bridgeBefore
                          .get("acknowledged_at", java.time.OffsetDateTime.class)
                          .toInstant());
      RegionBridgeRedisState regionRedisBefore =
          snapshotRegionBridgeRedisState(redis, bridgeBefore, regionBridge.runtimeEntityId());
      // An exact bridge retry may renew the lease, but Account-member repair must not.
      long leaseExpiresAtBefore = redis.admin().pexpiretime(regionLeaseKey(bridgeBefore));
      Set<String> accountMembersBefore =
          snapshotAccountMembers(redis, bridgeBefore.get("account_id", UUID.class));
      String accountControlImageBefore =
          accountControlImage(dsl, bridgeBefore.get("account_id", UUID.class));
      var inventoryBefore = inventory.readSnapshot();
      var accountRepairOwner =
          new CanonicalGameplayAccountMemberRepairOwner(dsl, redis.ownerClient(), catalog);

      CanonicalGameplayAccountMemberAcknowledgement acknowledgement =
          accountRepairOwner.repair(regionBridge.transitionId());
      var inventoryAfterAcknowledgement = inventory.readSnapshot();
      BigInteger expectedRevision = bridgeRevision.add(BigInteger.ONE);
      Record bridgeAfter =
          Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT * FROM game_session_canonical_binding_region_bridge_obligation"
                      + " WHERE transition_id = ?",
                  regionBridge.transitionId()),
              "region bridge acknowledgement after member repair");
      String bridgeEvidenceAfter =
          dsl.fetchSingle(
                  "SELECT (to_jsonb(obligation) - 'inventory_revision')::text AS image"
                      + " FROM game_session_canonical_binding_region_bridge_obligation obligation"
                      + " WHERE transition_id = ?",
                  regionBridge.transitionId())
              .get("image", String.class);
      RegionBridgeRedisState regionRedisAfterAcknowledgement =
          snapshotRegionBridgeRedisState(redis, bridgeAfter, regionBridge.runtimeEntityId());
      Set<String> accountMembersAfter = snapshotAccountMembers(redis, acknowledgement.accountId());
      String accountControlImageAfterAcknowledgement =
          accountControlImage(dsl, acknowledgement.accountId());
      Set<String> expectedAccountMembers = new java.util.TreeSet<>(accountMembersBefore);
      expectedAccountMembers.add(acknowledgement.member());
      boolean sharedRevisionPropagated =
          inventoryAfterAcknowledgement.inventoryRevision().equals(expectedRevision)
              && inventoryAfterAcknowledgement.bindings().size() == 1
              && "PROVISIONAL"
                  .equals(inventoryAfterAcknowledgement.bindings().getFirst().lifecycle().name())
              && "ACKNOWLEDGED"
                  .equals(
                      inventoryAfterAcknowledgement
                          .bindings()
                          .getFirst()
                          .accountIndexState()
                          .name())
              && "REPAIR_REQUIRED"
                  .equals(
                      inventoryAfterAcknowledgement.bindings().getFirst().issuerIndexState().name())
              && inventoryAfterAcknowledgement
                  .bindings()
                  .getFirst()
                  .inventoryRevision()
                  .equals(expectedRevision)
              && inventoryAfterAcknowledgement.transitions().size() == 1
              && "PROVISIONAL"
                  .equals(inventoryAfterAcknowledgement.transitions().getFirst().status().name())
              && inventoryAfterAcknowledgement
                  .transitions()
                  .getFirst()
                  .inventoryRevision()
                  .equals(expectedRevision)
              && inventoryAfterAcknowledgement.reservations().size() == 1
              && inventoryAfterAcknowledgement
                  .reservations()
                  .getFirst()
                  .inventoryRevision()
                  .equals(expectedRevision)
              && inventoryAfterAcknowledgement.accountIndexObligations().size() == 1
              && "ACKNOWLEDGED"
                  .equals(
                      inventoryAfterAcknowledgement
                          .accountIndexObligations()
                          .getFirst()
                          .status()
                          .name())
              && inventoryAfterAcknowledgement
                  .accountIndexObligations()
                  .getFirst()
                  .inventoryRevision()
                  .equals(expectedRevision)
              && inventoryAfterAcknowledgement.issuerIndexObligations().size() == 1
              && "REQUIRED"
                  .equals(
                      inventoryAfterAcknowledgement
                          .issuerIndexObligations()
                          .getFirst()
                          .status()
                          .name())
              && inventoryAfterAcknowledgement
                  .issuerIndexObligations()
                  .getFirst()
                  .inventoryRevision()
                  .equals(expectedRevision)
              && inventoryAfterAcknowledgement.regionBridgeObligations().size() == 1
              && "ACKNOWLEDGED"
                  .equals(
                      inventoryAfterAcknowledgement
                          .regionBridgeObligations()
                          .getFirst()
                          .status()
                          .name())
              && inventoryAfterAcknowledgement
                  .regionBridgeObligations()
                  .getFirst()
                  .inventoryRevision()
                  .equals(expectedRevision)
              && "RESERVED"
                  .equals(
                      inventoryAfterAcknowledgement.reservations().getFirst().lifecycle().name())
              && new BigInteger(
                      Objects.requireNonNull(
                              bridgeAfter.get("inventory_revision"),
                              "region acknowledgement inventory revision after member repair")
                          .toString())
                  .equals(expectedRevision);
      boolean bridgeAcknowledgementEvidenceUnchanged =
          originalAcknowledgementMatchesBridgeProof
              && bridgeEvidenceBefore.equals(bridgeEvidenceAfter)
              && "ACKNOWLEDGED".equals(bridgeAfter.get("status", String.class));
      boolean physicalBridgeEvidenceUnchanged =
          regionRedisBefore.equals(regionRedisAfterAcknowledgement)
              && leaseExpiresAtBefore == redis.admin().pexpiretime(regionLeaseKey(bridgeAfter))
              && regionRedisBefore.leaseValue() != null
              && regionRedisBefore.metadata().size() == 5
              && regionRedisBefore.sessionBindingValue().size() == 2;
      boolean accountMemberAddedExactly = expectedAccountMembers.equals(accountMembersAfter);
      boolean accountControlStatePreserved =
          accountControlImageBefore.equals(accountControlImageAfterAcknowledgement);
      String memberRepairOperationImageAfterAcknowledgement =
          dsl.fetchSingle(
                  "SELECT to_jsonb(operation)::text AS image"
                      + " FROM game_session_canonical_account_member_repair_operation operation"
                      + " WHERE operation_id = ?",
                  acknowledgement.operationId())
              .get("image", String.class);
      String accountCoverageControlImageAfterAcknowledgement =
          dsl.fetchSingle(
                  "SELECT to_jsonb(control)::text AS image"
                      + " FROM game_session_canonical_account_coverage_control control"
                      + " WHERE account_id = ?",
                  acknowledgement.accountId())
              .get("image", String.class);

      CanonicalGameplayAccountMemberAcknowledgement retry =
          accountRepairOwner.repair(regionBridge.transitionId());
      var inventoryAfterRetry = inventory.readSnapshot();
      Record bridgeAfterRetry =
          Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT * FROM game_session_canonical_binding_region_bridge_obligation"
                      + " WHERE transition_id = ?",
                  regionBridge.transitionId()),
              "region bridge acknowledgement after exact member retry");
      String bridgeEvidenceAfterRetry =
          dsl.fetchSingle(
                  "SELECT (to_jsonb(obligation) - 'inventory_revision')::text AS image"
                      + " FROM game_session_canonical_binding_region_bridge_obligation obligation"
                      + " WHERE transition_id = ?",
                  regionBridge.transitionId())
              .get("image", String.class);
      String memberRepairOperationImageAfterRetry =
          dsl.fetchSingle(
                  "SELECT to_jsonb(operation)::text AS image"
                      + " FROM game_session_canonical_account_member_repair_operation operation"
                      + " WHERE operation_id = ?",
                  acknowledgement.operationId())
              .get("image", String.class);
      String accountCoverageControlImageAfterRetry =
          accountControlImage(dsl, acknowledgement.accountId());
      boolean exactMemberRetryPreservedState =
          acknowledgement.equals(retry)
              && inventoryAfterAcknowledgement.equals(inventoryAfterRetry)
              && bridgeEvidenceAfter.equals(bridgeEvidenceAfterRetry)
              && memberRepairOperationImageAfterAcknowledgement.equals(
                  memberRepairOperationImageAfterRetry)
              && accountCoverageControlImageAfterAcknowledgement.equals(
                  accountCoverageControlImageAfterRetry)
              && regionRedisAfterAcknowledgement.equals(
                  snapshotRegionBridgeRedisState(
                      redis, bridgeAfterRetry, regionBridge.runtimeEntityId()))
              && leaseExpiresAtBefore == redis.admin().pexpiretime(regionLeaseKey(bridgeAfterRetry))
              && accountMembersAfter.equals(
                  snapshotAccountMembers(redis, acknowledgement.accountId()));
      if (!sharedRevisionPropagated
          || !bridgeAcknowledgementEvidenceUnchanged
          || !physicalBridgeEvidenceUnchanged
          || !accountMemberAddedExactly
          || !accountControlStatePreserved
          || !exactMemberRetryPreservedState
          || inventoryBefore.inventoryRevision().compareTo(bridgeRevision) != 0) {
        throw new IllegalStateException(
            "Reverse-order region and Account-member acknowledgements did not preserve exact evidence");
      }
      return new MemberRepairProof(
          regionBridge,
          acknowledgement,
          bridgeRevision,
          expectedRevision,
          sharedRevisionPropagated,
          bridgeAcknowledgementEvidenceUnchanged,
          physicalBridgeEvidenceUnchanged,
          accountMemberAddedExactly,
          accountControlStatePreserved,
          exactMemberRetryPreservedState);
    }
  }

  /**
   * Runs both candidates through one owner and its retained private grant. Both bindings must use
   * the same resolver instance, configured to route each exact request (including deadline-aware
   * reads). A separate preliminary resolution is not proof that the retained owner can resolve it.
   */
  public static TwoBindingProof installAndBridgeTwoCandidates(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest firstWorldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver firstWorldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient firstEntityReferenceClient,
      SecondBinding secondBinding)
      throws Exception {
    java.util.Objects.requireNonNull(firstWorldRegionResolver, "firstWorldRegionResolver");
    java.util.Objects.requireNonNull(secondBinding, "secondBinding");
    if (firstWorldRegionResolver != secondBinding.worldRegionResolver()) {
      throw new IllegalArgumentException(
          "Both bindings require the same resolver routing their exact World requests");
    }
    return installAndBridgeInternal(
        dsl,
        redisHost,
        redisPort,
        firstWorldRequest,
        currentTarget,
        firstWorldRegionResolver,
        firstEntityReferenceClient,
        java.util.Objects.requireNonNull(secondBinding, "secondBinding"));
  }

  /** Runs the World movement check while the genuine region grant and its owner client are live. */
  public static TwoBindingProof installAndBridgeTwoCandidates(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      SecondBinding secondBinding,
      String namespace,
      Consumer<LiveMovementDispatch> exerciseMovement)
      throws Exception {
    return installAndBridgeInternal(
        dsl,
        redisHost,
        redisPort,
        worldRequest,
        currentTarget,
        worldRegionResolver,
        entityReferenceClient,
        secondBinding,
        null,
        null,
        existing -> {
          var installation = existing.installation();
          var status =
              new CanonicalGameplayRegionRuntimeStatusRepository(dsl)
                  .find(installation.source)
                  .orElseThrow();
          var service =
              new CanonicalMovementDispatchReadGrpcService(
                  namespace,
                  new CanonicalMovementRootRepository(dsl),
                  plan -> Optional.of(installation));
          var retainedPlacement =
              dsl.fetchSingle(
                      "SELECT movement_placement_request"
                          + " FROM game_session_canonical_binding_region_bridge_obligation WHERE transition_id = ?",
                      existing.acknowledgement().obligation().transitionId())
                  .get(0, byte[].class);
          if (!java.util.Arrays.equals(retainedPlacement, worldRequest.toByteArray())) {
            throw new IllegalStateException("Region acknowledgement lost the exact World selector");
          }
          final CanonicalInitialPlayerLocationRequest placement;
          try {
            placement = CanonicalInitialPlayerLocationRequest.parseFrom(retainedPlacement);
          } catch (com.google.protobuf.InvalidProtocolBufferException invalid) {
            throw new IllegalStateException("Retained World selector is unavailable", invalid);
          }
          exerciseMovement.accept(
              new LiveMovementDispatch(
                  service,
                  placement,
                  status.regionId(),
                  status.regionEpoch(),
                  status.executorFence().longValueExact()));
        },
        null);
  }

  public record LiveMovementDispatch(
      BindableService service,
      CanonicalInitialPlayerLocationRequest placement,
      UUID regionId,
      long regionEpoch,
      long executorFence) {
    public LiveMovementDispatch {
      placement = copyPlacement(placement);
    }

    @Override
    public CanonicalInitialPlayerLocationRequest placement() {
      return copyPlacement(placement);
    }

    private static CanonicalInitialPlayerLocationRequest copyPlacement(
        CanonicalInitialPlayerLocationRequest placement) {
      return placement == null ? null : placement.toBuilder().build();
    }
  }

  private static TwoBindingProof installAndBridgeInternal(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      SecondBinding secondBinding)
      throws Exception {
    return installAndBridgeInternal(
        dsl,
        redisHost,
        redisPort,
        worldRequest,
        currentTarget,
        worldRegionResolver,
        entityReferenceClient,
        secondBinding,
        null);
  }

  private static TwoBindingProof installAndBridgeInternal(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      SecondBinding secondBinding,
      AtomicReference<CompatibilityTakeoverProof> compatibilityTakeoverProofCapture)
      throws Exception {
    return installAndBridgeInternal(
        dsl,
        redisHost,
        redisPort,
        worldRequest,
        currentTarget,
        worldRegionResolver,
        entityReferenceClient,
        secondBinding,
        compatibilityTakeoverProofCapture,
        null,
        null,
        null);
  }

  private static TwoBindingProof installAndBridgeInternal(
      DSLContext dsl,
      String redisHost,
      int redisPort,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      SecondBinding secondBinding,
      AtomicReference<CompatibilityTakeoverProof> compatibilityTakeoverProofCapture,
      CanonicalPlayerCreatedRuntimeReferenceClient createdReferenceClient,
      java.util.function.Consumer<ExistingBinding> afterBridge,
      BridgeSqlPhaseRunner phaseRunner)
      throws Exception {
    UUID transitionId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    var resolved = worldRegionResolver.resolve(worldRequest);
    requireExactCurrentTarget(worldRequest, currentTarget);
    var secondResolved =
        secondBinding == null ? null : worldRegionResolver.resolve(secondBinding.worldRequest());
    if (secondBinding != null) {
      requireExactCurrentTarget(secondBinding.worldRequest(), secondBinding.currentTarget());
    }
    var identity =
        new CanonicalGameplayBindingIdentity(
            UUID.fromString(worldRequest.getCanonicalAccountUuid()),
            currentTarget.canonicalTenantId(),
            currentTarget.playableStateNamespaceId(),
            UUID.fromString(worldRequest.getCharacterUuid()),
            currentTarget.playableStateScope(),
            currentTarget.canonicalGameInstanceId(),
            currentTarget.gameInstanceId(),
            sessionId.toString(),
            resolved.operationalRegionId(),
            BigInteger.ONE,
            GameSessionAccountDelegationProfile.ISSUER,
            BigInteger.ONE,
            BigInteger.ONE,
            BigInteger.ONE,
            BigInteger.valueOf(64));

    var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
    establishActualLegacyDisposition(dsl);
    var transitionRequest =
        new CanonicalGameplayBindingTransitionRequest(
            transitionId,
            UUID.randomUUID(),
            identity,
            new CanonicalIssuerReservationFenceEvidence(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                BigInteger.ONE,
                BigInteger.ONE,
                BigInteger.ONE),
            null,
            null);
    var prepared = inventory.prepare(transitionRequest);
    AccountGameplayAdmissionLeaseEvidence lease =
        controlledNewBindingLease(identity, currentTarget, prepared.bindingGeneration());
    var decision =
        new CanonicalGameplayAdmissionDecision(
            transitionId, lease, identity, prepared.bindingGeneration(), null, currentTarget);
    inventory.markProvisional(inventory.readProvisionalCasEvidence(transitionId), decision);

    try (var redis = RegionRedis.open(redisHost, redisPort)) {
      var scriptCatalog =
          RedisScriptCatalog.fromContributions(
              List.of(
                  new CanonicalGameplayRegionLeaseRedisScriptContribution(),
                  new CanonicalGameplayRegionBindingBridgeRedisScriptContribution()));
      var stableSource = new ControlledStableIncarnationSource();
      var runtimeIdentity =
          new RuntimeIdentity(
              "game-session-service",
              "region-owner-composition",
              "localhost",
              Instant.now(),
              "test",
              "test",
              "controlled-test-image");
      CanonicalPreseededActorRuntimeReferenceClient bridgeEntityReferenceClient =
          secondBinding == null ? entityReferenceClient : secondBinding.entityReferenceClient();
      var leaseOwner =
          CanonicalGameplayRegionLeaseOwnerFactory.compose(
              dsl,
              redis.ownerClient(),
              redis.ownerUri,
              scriptCatalog,
              stableSource,
              worldRegionResolver,
              runtimeIdentity,
              Duration.ofSeconds(30),
              Clock.systemUTC());
      var bridgeOwner =
          new CanonicalGameplayRegionBindingBridgeOwner(
              leaseOwner, bridgeEntityReferenceClient, createdReferenceClient);
      // Two players use the process custody that ordinary admission uses. It has no transfer owner.
      var custody =
          secondBinding == null
              ? null
              : redis.closeWithClients(
                  // The proofs below compare exact state, so renewal runs only when they ask.
                  new OrdinaryGameplayRegionCustody(leaseOwner, null, Clock.systemUTC()));
      var installation =
          custody == null
              ? bridgeOwner.installForTransition(transitionId, worldRequest)
              : custody.install(identity, transitionId, worldRequest, Long.MAX_VALUE);
      var firstAcknowledgement =
          phaseRunner == null
              ? bridgeOwner.bridge(installation)
              : bridgeOwner.bridge(installation, actualBridgeSqlPhaseRunner(phaseRunner));
      var lostReplyRetry = bridgeOwner.bridge(installation);
      var acknowledged = firstAcknowledgement.obligation();
      var replayed = lostReplyRetry.obligation();
      if (!acknowledged.equals(replayed)
          || acknowledged.status()
              != CanonicalGameplayBindingRegionBridgeObligation.Status.ACKNOWLEDGED) {
        throw new IllegalStateException("Exact first-NEW region bridge retry changed its SQL ACK");
      }
      requireMaterializedBridgeCaptured(dsl, transitionId);
      var status =
          new CanonicalGameplayRegionRuntimeStatusRepository(dsl)
              .find(installation.source)
              .orElseThrow();
      if (status.paused()
          || status.regionEpoch() != 1L
          || status.lastCommittedTickId() != -1L
          || !"game-session-service".equals(status.ownerService())) {
        throw new IllegalStateException("Initial region SQL fence is not the expected live owner");
      }
      if (secondBinding != null) {
        requireWorldMovementGrant(identity, installation, status.executorFence().longValueExact());
        requireOrdinaryMovementLedger(dsl, installation);
      }
      String initialMetaKey =
          CanonicalGameplayRegionRedisKeys.meta(
              identity.tenantId(), identity.gameInstanceId(), status.regionId());
      byte[] redisKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  identity.tenantId(), identity.gameInstanceId(), status.regionId()));
      byte[] currentTickState =
          redis.admin().hget(ascii(initialMetaKey), ascii("current_tick_state"));
      if (!Arrays.equals(currentTickState, ascii("APPLIED"))) {
        throw new IllegalStateException("Canonical Redis initial timeline metadata is absent");
      }
      Proof firstProof =
          new Proof(
              transitionId,
              sessionId,
              identity.regionId(),
              resolved.canonicalRegionInstanceId(),
              status.lifecycleEpoch(),
              status.lifecycleRowVersion(),
              status.regionEpoch(),
              status.executorFence(),
              acknowledged.bridgeOperationId(),
              acknowledged.runtimeEntityId(),
              acknowledged.entityProjectionGeneration(),
              acknowledged.entityProjectionFence(),
              acknowledged.entityReferenceDigest(),
              acknowledged.worldSourceDigest(),
              acknowledged.redisReadbackDigest(),
              acknowledged.inventoryRevision(),
              acknowledged.acknowledgedAt(),
              acknowledged.equals(replayed));
      if (afterBridge != null) {
        afterBridge.accept(new ExistingBinding(bridgeOwner, installation, firstAcknowledgement));
      }
      if (secondBinding == null) {
        if (compatibilityTakeoverProofCapture != null) {
          compatibilityTakeoverProofCapture.set(
              refuseCompatibilityTakeoverAfterAcknowledgement(
                  dsl,
                  redis,
                  scriptCatalog,
                  stableSource,
                  worldRegionResolver,
                  bridgeEntityReferenceClient,
                  worldRequest,
                  firstProof,
                  installation));
        }
        return new TwoBindingProof(firstProof, null, null, true, true, true, true, true);
      }

      AccountAbortProof firstAbort = abortAfterBridge(dsl, firstProof);
      Record firstTimelineBefore =
          dsl.fetchOne(
              "SELECT * FROM game_session_region_timeline_preparation"
                  + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
              identity.tenantId(),
              identity.gameInstanceId(),
              identity.regionId());
      Objects.requireNonNull(firstTimelineBefore, "first timeline source row");
      String firstTimelineOperationId =
          Objects.requireNonNull(
                  firstTimelineBefore.get("initialization_operation_id", UUID.class),
                  "first initialization operation")
              .toString();
      String firstTimelineDigest = firstTimelineBefore.get("preparation_digest", String.class);
      String firstWorldSourceDigest = firstTimelineBefore.get("world_source_digest", String.class);
      byte[] firstLifecycleRequest =
          firstTimelineBefore.get("lifecycle_request_bytes", byte[].class);
      byte[] firstMetaOperation =
          redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_operation_id"));
      byte[] firstMetaDigest =
          redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_source_digest"));
      Map<String, String> firstMetadata = metadataImage(redis, initialMetaKey);

      UUID secondTransitionId = UUID.randomUUID();
      UUID secondSessionId = UUID.randomUUID();
      var secondIdentity =
          new CanonicalGameplayBindingIdentity(
              UUID.fromString(secondBinding.worldRequest().getCanonicalAccountUuid()),
              secondBinding.currentTarget().canonicalTenantId(),
              secondBinding.currentTarget().playableStateNamespaceId(),
              UUID.fromString(secondBinding.worldRequest().getCharacterUuid()),
              secondBinding.currentTarget().playableStateScope(),
              secondBinding.currentTarget().canonicalGameInstanceId(),
              secondBinding.currentTarget().gameInstanceId(),
              secondSessionId.toString(),
              secondResolved.operationalRegionId(),
              BigInteger.ONE,
              GameSessionAccountDelegationProfile.ISSUER,
              BigInteger.ONE,
              BigInteger.ONE,
              BigInteger.ONE,
              BigInteger.valueOf(64));
      var secondPrepared =
          inventory.prepare(
              new CanonicalGameplayBindingTransitionRequest(
                  secondTransitionId,
                  UUID.randomUUID(),
                  secondIdentity,
                  new CanonicalIssuerReservationFenceEvidence(
                      UUID.randomUUID(),
                      UUID.randomUUID(),
                      UUID.randomUUID(),
                      BigInteger.ONE,
                      BigInteger.ONE,
                      BigInteger.ONE),
                  null,
                  null));
      AccountGameplayAdmissionLeaseEvidence secondLease =
          controlledNewBindingLease(
              secondIdentity, secondBinding.currentTarget(), secondPrepared.bindingGeneration());
      inventory.markProvisional(
          inventory.readProvisionalCasEvidence(secondTransitionId),
          new CanonicalGameplayAdmissionDecision(
              secondTransitionId,
              secondLease,
              secondIdentity,
              secondPrepared.bindingGeneration(),
              null,
              secondBinding.currentTarget()));
      var reference =
          secondBinding
              .entityReferenceClient()
              .read(preseededEntityRequest(secondBinding.worldRequest()));
      var secondBindingKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.sessionBinding(
                  secondIdentity.tenantId(),
                  secondIdentity.gameInstanceId(),
                  secondIdentity.regionId(),
                  reference.runtimeEntityId().value()));
      if (!"none".equals(redis.admin().type(secondBindingKey))) {
        throw new IllegalStateException("Fixture requires an unbridged second Redis binding");
      }
      byte[] firstBindingKey =
          ascii(
              CanonicalGameplayRegionRedisKeys.sessionBinding(
                  identity.tenantId(),
                  identity.gameInstanceId(),
                  identity.regionId(),
                  firstProof.runtimeEntityId()));
      if (secondBinding.freshGrant()) {
        // The first private handle is deliberately not reused. Expire only this test-owned lease.
        if (!redis.admin().pexpire(redisKey, 0L)) {
          throw new IllegalStateException("Fixture requires a live region grant to expire");
        }
        var compatibilityOwner =
            CanonicalGameplayRegionBindingBridgeOwnerFactory.compose(
                dsl,
                redis.ownerClient(),
                redis.ownerUri,
                scriptCatalog,
                stableSource,
                secondBinding.worldRegionResolver(),
                secondBinding.entityReferenceClient(),
                new RuntimeIdentity(
                    "game-session-service",
                    "region-owner-composition-replacement",
                    "localhost",
                    Instant.now(),
                    "test",
                    "test",
                    "controlled-test-image"),
                Duration.ofSeconds(30),
                Clock.systemUTC());
        var beforeFenceSequence = regionFenceSequence(dsl);
        var beforeTakeover =
            snapshotRegionOwnerSqlState(
                dsl, identity.tenantId(), identity.gameInstanceId(), identity.regionId());
        var redisBeforeTakeover = snapshotRegionRedisState(redis, redisKey, initialMetaKey);
        var firstBridgeSqlBeforeTakeover =
            snapshotBridgeSqlState(
                dsl,
                identity.tenantId(),
                identity.gameInstanceId(),
                identity.regionId(),
                transitionId);
        var bridgeSqlBeforeTakeover =
            snapshotBridgeSqlState(
                dsl,
                identity.tenantId(),
                identity.gameInstanceId(),
                identity.regionId(),
                secondTransitionId);
        byte[] firstBindingBeforeTakeover = redis.admin().dump(firstBindingKey);
        long firstBindingExpiryBeforeTakeover = redis.admin().pexpiretime(firstBindingKey);
        if (firstBindingBeforeTakeover == null) {
          throw new IllegalStateException("Fixture requires the first actor's Redis binding");
        }
        try {
          requireNoCompatibilityLeaseAcquire(
              redis,
              () ->
                  compatibilityOwner.installForTransition(
                      secondTransitionId, secondBinding.worldRequest()));
          throw new AssertionError("Compatibility takeover unexpectedly succeeded");
        } catch (IllegalStateException expected) {
          if (!CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED.equals(expected.getMessage())) {
            throw new AssertionError(
                "Compatibility takeover must be refused by the retained region lease", expected);
          }
          if (!redisBeforeTakeover.equals(snapshotRegionRedisState(redis, redisKey, initialMetaKey))
              || !"none".equals(redis.admin().type(secondBindingKey))
              || !Arrays.equals(firstBindingBeforeTakeover, redis.admin().dump(firstBindingKey))
              || firstBindingExpiryBeforeTakeover != redis.admin().pexpiretime(firstBindingKey)
              || !beforeFenceSequence.equals(regionFenceSequence(dsl))
              || !firstBridgeSqlBeforeTakeover.equals(
                  snapshotBridgeSqlState(
                      dsl,
                      identity.tenantId(),
                      identity.gameInstanceId(),
                      identity.regionId(),
                      transitionId))
              || !bridgeSqlBeforeTakeover.equals(
                  snapshotBridgeSqlState(
                      dsl,
                      identity.tenantId(),
                      identity.gameInstanceId(),
                      identity.regionId(),
                      secondTransitionId))
              || !beforeTakeover.equals(
                  snapshotRegionOwnerSqlState(
                      dsl, identity.tenantId(), identity.gameInstanceId(), identity.regionId()))) {
            throw new AssertionError(
                "Refused compatibility takeover changed region state", expected);
          }
          throw expected;
        }
      }
      var secondInstallation =
          custody.install(
              secondIdentity, secondTransitionId, secondBinding.worldRequest(), Long.MAX_VALUE);
      if (secondBinding.expireBeforeBridge()) {
        if (!redis.admin().pexpire(redisKey, 0L)) {
          throw new IllegalStateException("Fixture requires a live reused region grant to expire");
        }
        Supplier<List<List<String>>> readSql =
            () ->
                snapshotBridgeSqlState(
                    dsl,
                    identity.tenantId(),
                    identity.gameInstanceId(),
                    identity.regionId(),
                    secondTransitionId);
        Supplier<RegionRedisState> readTimeline =
            () -> snapshotRegionRedisState(redis, redisKey, initialMetaKey);
        var sqlBefore = readSql.get();
        var timelineBefore = readTimeline.get();
        byte[] firstBindingBefore = redis.admin().dump(firstBindingKey);
        long firstBindingExpiryBefore = redis.admin().pexpiretime(firstBindingKey);
        if (timelineBefore.metadataTtlMillis() != -1L
            || firstBindingBefore == null
            || redis.admin().dump(secondBindingKey) != null) {
          throw new IllegalStateException(
              "Fixture requires persistent timeline metadata, the first actor's binding and an"
                  + " unbridged second binding");
        }
        Runnable requireUnchangedState =
            () -> {
              if (!sqlBefore.equals(readSql.get())
                  || !timelineBefore.equals(readTimeline.get())
                  || !Arrays.equals(firstBindingBefore, redis.admin().dump(firstBindingKey))
                  || firstBindingExpiryBefore != redis.admin().pexpiretime(firstBindingKey)
                  || redis.admin().dump(secondBindingKey) != null) {
                throw new IllegalStateException("Expired grant refusal changed SQL or Redis");
              }
            };
        requireExpiredGrantRefusal(() -> bridgeOwner.bridge(secondInstallation), "renew");
        requireUnchangedState.run();
        requireExpiredGrantRefusal(
            () ->
                bridgeOwner.installForTransition(
                    installation, secondTransitionId, secondBinding.worldRequest()),
            "requireCurrent");
        requireUnchangedState.run();
        return new TwoBindingProof(firstProof, null, firstAbort, false, false, false, false, true);
      }
      var secondAcknowledgement = bridgeOwner.bridge(secondInstallation).obligation();
      var secondLostReplyRetry = bridgeOwner.bridge(secondInstallation).obligation();
      requireMaterializedBridgeCaptured(dsl, secondTransitionId);
      if (!secondAcknowledgement.equals(secondLostReplyRetry)
          || secondAcknowledgement.status()
              != CanonicalGameplayBindingRegionBridgeObligation.Status.ACKNOWLEDGED
          || secondAcknowledgement.transitionId().equals(acknowledged.transitionId())
          || secondAcknowledgement.bridgeOperationId().equals(acknowledged.bridgeOperationId())
          || !secondAcknowledgement
              .inventoryRevision()
              .equals(secondLostReplyRetry.inventoryRevision())) {
        throw new IllegalStateException("Second binding did not retain its independent exact ACK");
      }
      requireCustodyServesReturningPlayer(
          dsl,
          redis,
          redisKey,
          leaseOwner,
          custody,
          secondIdentity,
          secondInstallation,
          () -> bridgeOwner.bridge(custodyInstallation(custody, secondIdentity)).obligation(),
          secondAcknowledgement);
      var secondOrigin =
          net.firedevops.firemud.gamesession.binding.CanonicalGameplayActorOrigins.fromWorldRequest(
              secondBinding.worldRequest());
      if (!secondAcknowledgement.actorOrigin().equals(secondOrigin)
          || secondAcknowledgement.actorOrigin().equals(acknowledged.actorOrigin())) {
        throw new IllegalStateException(
            "Later actor bridge did not retain its distinct original origin");
      }
      var secondStatus =
          new CanonicalGameplayRegionRuntimeStatusRepository(dsl)
              .find(secondInstallation.source)
              .orElseThrow();
      Record firstTimelineAfter =
          dsl.fetchOne(
              "SELECT * FROM game_session_region_timeline_preparation"
                  + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
              identity.tenantId(),
              identity.gameInstanceId(),
              identity.regionId());
      byte[] secondMetaOperation =
          redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_operation_id"));
      byte[] secondMetaDigest =
          redis.admin().hget(ascii(initialMetaKey), ascii("first_timeline_source_digest"));
      Map<String, String> secondMetadata = metadataImage(redis, initialMetaKey);
      byte[] secondMetaRegionEpoch =
          redis.admin().hget(ascii(initialMetaKey), ascii("region_epoch"));
      byte[] secondMetaTickId = redis.admin().hget(ascii(initialMetaKey), ascii("current_tick_id"));
      byte[] secondMetaTickState =
          redis.admin().hget(ascii(initialMetaKey), ascii("current_tick_state"));
      Objects.requireNonNull(firstTimelineAfter, "retained timeline source row");
      // Same-grant reuse must preserve the complete row, including its update timestamp.
      List<String> changedPreparationColumns =
          Arrays.stream(firstTimelineBefore.fields())
              .map(field -> field.getName())
              .filter(column ->
                  !Objects.deepEquals(
                      firstTimelineBefore.get(column), firstTimelineAfter.get(column)))
              .toList();
      boolean preparationGrantMatchesCurrent =
          Objects.equals(
                  firstTimelineAfter.get("executor_fence", Long.class),
                  secondStatus.executorFence().longValueExact())
              && Objects.equals(
                  firstTimelineAfter.get("lease_token_correlation", String.class),
                  secondStatus.leaseTokenCorrelation());
      boolean unchangedTimeline =
          changedPreparationColumns.isEmpty()
              && firstTimelineOperationId.equals(
                  Objects.requireNonNull(
                          firstTimelineAfter.get("initialization_operation_id", UUID.class),
                          "retained initialization operation")
                      .toString())
              && transitionId.equals(firstTimelineAfter.get("transition_id", UUID.class))
              && Arrays.equals(
                  firstLifecycleRequest,
                  firstTimelineAfter.get("lifecycle_request_bytes", byte[].class))
              && firstTimelineDigest.equals(
                  firstTimelineAfter.get("preparation_digest", String.class))
              && firstWorldSourceDigest.equals(
                  firstTimelineAfter.get("world_source_digest", String.class))
              && Arrays.equals(firstMetaOperation, secondMetaOperation)
              && Arrays.equals(firstMetaDigest, secondMetaDigest)
              && Arrays.equals(secondMetaRegionEpoch, ascii("1"))
              && Arrays.equals(secondMetaTickId, ascii("-1"))
              && Arrays.equals(secondMetaTickState, ascii("APPLIED"))
              && secondStatus.regionEpoch() == 1L
              && secondStatus.lastCommittedTickId() == -1L;
      if (!unchangedTimeline
          || !preparationGrantMatchesCurrent
          || !status.leaseTokenCorrelation().equals(secondStatus.leaseTokenCorrelation())
          || !status.executorFence().equals(secondStatus.executorFence())
          || redis.admin().pttl(redisKey) <= 0L
          || redis.admin().pttl(ascii(initialMetaKey)) != -1L) {
        throw new IllegalStateException(
            "Second binding changed first timeline provenance or lost the live region grant; "
                + "changed preparation columns="
                + changedPreparationColumns
                + ", preparation grant matches current="
                + preparationGrantMatchesCurrent);
      }
      boolean regionLeaseStillLive = redis.admin().pttl(redisKey) > 0L;
      List<List<String>> sqlBeforeForeignOwner =
          snapshotRegionOwnerSqlState(
              dsl, identity.tenantId(), identity.gameInstanceId(), identity.regionId());
      RegionRedisState redisBeforeForeignOwner =
          snapshotRegionRedisState(redis, redisKey, initialMetaKey);
      var foreignBridgeOwner =
          CanonicalGameplayRegionBindingBridgeOwnerFactory.compose(
              dsl,
              redis.ownerClient(),
              redis.ownerUri,
              scriptCatalog,
              stableSource,
              worldRegionResolver,
              secondBinding.entityReferenceClient(),
              runtimeIdentity,
              Duration.ofSeconds(30),
              Clock.systemUTC());
      boolean foreignOwnerInstallationRejected;
      try {
        foreignBridgeOwner.installForTransition(
            installation, secondTransitionId, secondBinding.worldRequest());
        foreignOwnerInstallationRejected = false;
      } catch (IllegalStateException expected) {
        foreignOwnerInstallationRejected =
            "Canonical Game Session region owner requires current exact assignment and lease evidence"
                .equals(expected.getMessage());
      }
      boolean foreignOwnerCapabilityRejectedWithoutStateChange =
          foreignOwnerInstallationRejected
              && sqlBeforeForeignOwner.equals(
                  snapshotRegionOwnerSqlState(
                      dsl, identity.tenantId(), identity.gameInstanceId(), identity.regionId()))
              && redisBeforeForeignOwner.equals(
                  snapshotRegionRedisState(redis, redisKey, initialMetaKey))
              && redis.admin().pttl(redisKey) > 0L
              && redis.admin().pttl(ascii(initialMetaKey)) == -1L;
      if (!foreignOwnerCapabilityRejectedWithoutStateChange) {
        throw new IllegalStateException(
            "A foreign region owner accepted or changed state for another owner's installation");
      }
      if (!redis.admin().pexpire(redisKey, 0L)) {
        throw new IllegalStateException("The first private region grant could not be expired");
      }
      List<List<String>> sqlBeforeExpiredGrant =
          snapshotRegionOwnerSqlState(
              dsl, identity.tenantId(), identity.gameInstanceId(), identity.regionId());
      RegionRedisState redisBeforeExpiredGrant =
          snapshotRegionRedisState(redis, redisKey, initialMetaKey);
      boolean expiredGrantInstallationRejected;
      try {
        bridgeOwner.installForTransition(
            secondInstallation, secondTransitionId, secondBinding.worldRequest());
        expiredGrantInstallationRejected = false;
      } catch (IllegalStateException expected) {
        // Only the Redis lease check refuses without a cause; an earlier World failure would not.
        expiredGrantInstallationRejected =
            expected.getCause() == null
                && "Canonical Game Session region lease is unavailable"
                    .equals(expected.getMessage());
      }
      requireLapsedCustodyRefusal(
          leaseOwner,
          custody,
          secondIdentity,
          secondInstallation,
          () ->
              custody.install(
                  secondIdentity,
                  secondTransitionId,
                  secondBinding.worldRequest(),
                  Long.MAX_VALUE));
      boolean expiredGrantRejectedWithoutStateChange =
          expiredGrantInstallationRejected
              && sqlBeforeExpiredGrant.equals(
                  snapshotRegionOwnerSqlState(
                      dsl, identity.tenantId(), identity.gameInstanceId(), identity.regionId()))
              && redisBeforeExpiredGrant.equals(
                  snapshotRegionRedisState(redis, redisKey, initialMetaKey))
              && secondStatus.equals(
                  new CanonicalGameplayRegionRuntimeStatusRepository(dsl)
                      .find(secondInstallation.source)
                      .orElseThrow());
      if (!expiredGrantRejectedWithoutStateChange) {
        throw new IllegalStateException(
            "An expired private region grant was accepted or changed SQL/Redis state");
      }
      Proof secondProof =
          new Proof(
              secondTransitionId,
              secondSessionId,
              secondIdentity.regionId(),
              secondResolved.canonicalRegionInstanceId(),
              secondStatus.lifecycleEpoch(),
              secondStatus.lifecycleRowVersion(),
              secondStatus.regionEpoch(),
              secondStatus.executorFence(),
              secondAcknowledgement.bridgeOperationId(),
              secondAcknowledgement.runtimeEntityId(),
              secondAcknowledgement.entityProjectionGeneration(),
              secondAcknowledgement.entityProjectionFence(),
              secondAcknowledgement.entityReferenceDigest(),
              secondAcknowledgement.worldSourceDigest(),
              secondAcknowledgement.redisReadbackDigest(),
              secondAcknowledgement.inventoryRevision(),
              secondAcknowledgement.acknowledgedAt(),
              secondAcknowledgement.equals(secondLostReplyRetry));
      return new TwoBindingProof(
          firstProof,
          secondProof,
          firstAbort,
          unchangedTimeline,
          // The complete metadata hash, not only its provenance fields, stays unchanged.
          firstMetadata.equals(secondMetadata),
          regionLeaseStillLive,
          foreignOwnerCapabilityRejectedWithoutStateChange,
          expiredGrantRejectedWithoutStateChange);
    }
  }

  /** An ordinary installation keeps its provisional evidence and still owns region movement. */
  private static void requireOrdinaryMovementLedger(
      DSLContext dsl, CanonicalGameplayRegionLeaseOwner.Installation installation) {
    if (installation.evidence == null) {
      throw new IllegalStateException("Fixture requires an ordinary provisional installation");
    }
    installation
        .observeMovementLedger(
            new CanonicalMovementBatchRepository(dsl),
            CanonicalGameplayRegionExecutionCurrentness.Phase.READ,
            installation.movementDeadline())
        .requireClear();
  }

  private static CanonicalGameplayRegionLeaseOwner.Installation custodyInstallation(
      OrdinaryGameplayRegionCustody custody, CanonicalGameplayBindingIdentity identity) {
    return custody.serving(OrdinaryGameplayRegionCustody.Region.of(identity)).orElseThrow();
  }

  private static void requireCustodyServesReturningPlayer(
      DSLContext dsl,
      RegionRedis redis,
      byte[] redisKey,
      CanonicalGameplayRegionLeaseOwner leaseOwner,
      OrdinaryGameplayRegionCustody custody,
      CanonicalGameplayBindingIdentity identity,
      CanonicalGameplayRegionLeaseOwner.Installation current,
      Supplier<CanonicalGameplayBindingRegionBridgeObligation> bridgeCurrent,
      CanonicalGameplayBindingRegionBridgeObligation acknowledged) {
    if (custodyInstallation(custody, identity) != current) {
      throw new IllegalStateException("Custody does not serve the latest region installation");
    }
    requireOrdinaryMovementLedger(dsl, current);
    // Exercise the exact renewal check without installing a background timer.
    if (!redis.admin().pexpire(redisKey, 5_000L)) {
      throw new IllegalStateException("Fixture requires a live region grant to shorten");
    }
    leaseOwner.renewRegionGrant(current);
    if (redis.admin().pttl(redisKey) <= 20_000L) {
      throw new IllegalStateException("Region grant renewal did not extend the exact live grant");
    }
    var returned =
        custody.install(identity, current.transitionId, current.worldRequest, Long.MAX_VALUE);
    if (returned.grant != current.grant
        || !returned.status.executorFence().equals(current.status.executorFence())
        || custodyInstallation(custody, identity) != returned
        || !bridgeCurrent.get().equals(acknowledged)) {
      throw new IllegalStateException("A returning transition did not reuse the current grant");
    }
    requireOrdinaryMovementLedger(dsl, returned);
  }

  private static void requireLapsedCustodyRefusal(
      CanonicalGameplayRegionLeaseOwner leaseOwner,
      OrdinaryGameplayRegionCustody custody,
      CanonicalGameplayBindingIdentity identity,
      CanonicalGameplayRegionLeaseOwner.Installation lapsed,
      Supplier<CanonicalGameplayRegionLeaseOwner.Installation> install) {
    requireExpiredGrantRefusal(() -> leaseOwner.renewRegionGrant(lapsed), "renew");
    try {
      install.get();
    } catch (IllegalStateException refused) {
      if (CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED.equals(refused.getMessage())
          && custody.serving(OrdinaryGameplayRegionCustody.Region.of(identity)).isEmpty()) {
        return;
      }
      throw new IllegalStateException("Lapsed custody was not refused as lost", refused);
    }
    throw new IllegalStateException("Lapsed custody recreated a region grant");
  }

  private static CanonicalGameplayRegionBindingBridgeOwner.SqlPhaseRunner
      actualBridgeSqlPhaseRunner(BridgeSqlPhaseRunner fixtureRunner) {
    return new CanonicalGameplayRegionBindingBridgeOwner.SqlPhaseRunner() {
      @Override
      public <T> T run(
          CanonicalGameplayRegionBindingBridgeOwner.SqlPhase phase, Supplier<T> action) {
        return fixtureRunner.run(BridgeSqlPhase.valueOf(phase.name()), action);
      }
    };
  }

  private static Long regionFenceSequence(DSLContext dsl) {
    return Objects.requireNonNull(
        dsl.fetchSingle("SELECT last_value FROM game_session_region_executor_fence_seq")
            .get(0, Long.class));
  }

  private static CompatibilityTakeoverProof refuseCompatibilityTakeoverAfterAcknowledgement(
      DSLContext dsl,
      RegionRedis redis,
      RedisScriptCatalog scriptCatalog,
      ControlledStableIncarnationSource stableSource,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      CanonicalInitialPlayerLocationRequest worldRequest,
      Proof acknowledged,
      CanonicalGameplayRegionLeaseOwner.Installation originalInstallation) {
    String acknowledgedRowBeforeGrant = regionBridgeRowImage(dsl, acknowledged.transitionId());
    byte[] leaseKey =
        ascii(
            CanonicalGameplayRegionRedisKeys.lease(
                originalInstallation.source.tenantId(),
                originalInstallation.source.gameInstanceId(),
                originalInstallation.source.regionId()));
    if (!redis.admin().pexpire(leaseKey, 0L)) {
      throw new IllegalStateException("The acknowledged bridge grant could not be expired");
    }

    RuntimeIdentity replacementIdentity =
        new RuntimeIdentity(
            "game-session-service",
            "region-owner-composition-replacement",
            "localhost",
            Instant.now(),
            "test",
            "test",
            "controlled-test-image");
    var replacementOwner =
        CanonicalGameplayRegionBindingBridgeOwnerFactory.compose(
            dsl,
            redis.ownerClient(),
            redis.ownerUri,
            scriptCatalog,
            stableSource,
            worldRegionResolver,
            entityReferenceClient,
            replacementIdentity,
            Duration.ofSeconds(30),
            Clock.systemUTC());
    var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
    var beforeInventory = inventory.readSnapshot();
    var beforeRegion =
        snapshotRegionOwnerSqlState(
            dsl,
            originalInstallation.source.tenantId(),
            originalInstallation.source.gameInstanceId(),
            originalInstallation.source.regionId());
    Record acknowledgedRow =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT * FROM game_session_canonical_binding_region_bridge_obligation WHERE transition_id = ?",
                acknowledged.transitionId()));
    var beforePhysical =
        snapshotRegionBridgeRedisState(redis, acknowledgedRow, acknowledged.runtimeEntityId());
    var beforeFenceSequence = regionFenceSequence(dsl);
    String metaKey =
        CanonicalGameplayRegionRedisKeys.meta(
            originalInstallation.source.tenantId(),
            originalInstallation.source.gameInstanceId(),
            originalInstallation.source.regionId());
    String refusalMessage = null;
    try {
      requireNoCompatibilityLeaseAcquire(
          redis,
          () -> replacementOwner.installForTransition(acknowledged.transitionId(), worldRequest));
    } catch (IllegalStateException expected) {
      refusalMessage = expected.getMessage();
    }
    boolean replacementGrantInstalled = redis.admin().get(leaseKey) != null;
    boolean takeoverRefused =
        CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED.equals(refusalMessage)
            && !replacementGrantInstalled;
    var after =
        new CanonicalGameplayRegionRuntimeStatusRepository(dsl)
            .find(originalInstallation.source)
            .orElseThrow();
    if (!takeoverRefused
        || !beforeFenceSequence.equals(regionFenceSequence(dsl))
        || !beforeRegion.equals(
            snapshotRegionOwnerSqlState(
                dsl,
                originalInstallation.source.tenantId(),
                originalInstallation.source.gameInstanceId(),
                originalInstallation.source.regionId()))) {
      throw new IllegalStateException("Compatibility takeover mutated retained owner state");
    }
    return new CompatibilityTakeoverProof(
        acknowledged,
        after.executorFence(),
        replacementGrantInstalled,
        takeoverRefused,
        refusalMessage,
        acknowledgedRowBeforeGrant.equals(regionBridgeRowImage(dsl, acknowledged.transitionId())),
        beforeInventory.equals(inventory.readSnapshot()),
        beforePhysical.equals(
                snapshotRegionBridgeRedisState(
                    redis, acknowledgedRow, acknowledged.runtimeEntityId()))
            && "none".equals(redis.admin().type(leaseKey))
            && redis.admin().pttl(ascii(metaKey)) == -1L);
  }

  private static void requireNoCompatibilityLeaseAcquire(RegionRedis redis, Runnable attempt) {
    var acquireShas =
        Set.of(
            leaseAcquireDigest(
                redis, CanonicalGameplayRegionLeaseRedisScriptContribution.ACQUIRE_PATH),
            leaseAcquireDigest(
                redis, CanonicalGameplayRegionLeaseRedisScriptContribution.BOUNDED_ACQUIRE_PATH));
    var acquireCommand = new AtomicReference<RedisCommand<?, ?, ?>>();
    var listener =
        new CommandListener() {
          @Override
          public void commandStarted(CommandStartedEvent event) {
            var command = event.getCommand();
            if (command.getType() != CommandType.EVALSHA) return;
            String sha = command.getArgs().getFirstString();
            if (sha != null && acquireShas.contains(sha)) {
              acquireCommand.compareAndSet(null, command);
            }
          }
        };
    redis.ownerClient().addListener(listener);
    Throwable attemptFailure = null;
    try {
      attempt.run();
    } catch (RuntimeException | Error failure) {
      attemptFailure = failure;
      throw failure;
    } finally {
      redis.ownerClient().removeListener(listener);
      var command = acquireCommand.get();
      if (command != null) {
        throw new AssertionError(
            "Compatibility takeover submitted a lease acquire with result "
                + command.getOutput().get(),
            attemptFailure);
      }
    }
  }

  private static String leaseAcquireDigest(RegionRedis redis, String path) {
    try (var input =
        CanonicalGameplayRegionOwnerCompositionFixture.class.getResourceAsStream("/" + path)) {
      return redis.admin().digest(Objects.requireNonNull(input).readAllBytes());
    } catch (IOException failure) {
      throw new AssertionError("Cannot identify the region lease acquire script", failure);
    }
  }

  private static String regionBridgeRowImage(DSLContext dsl, UUID transitionId) {
    Record row =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT to_jsonb(obligation)::text AS image"
                    + " FROM game_session_canonical_binding_region_bridge_obligation obligation"
                    + " WHERE transition_id = ?",
                transitionId),
            "persisted region bridge obligation image");
    return Objects.requireNonNull(row.get("image", String.class), "region bridge row image");
  }

  private static boolean sameAbortSource(
      CanonicalGameplayAdmissionAbortSource expected,
      CanonicalGameplayAdmissionAbortSource actual) {
    var left = expected.originalDecision();
    var right = actual.originalDecision();
    // Independently loaded decisions are verified carriers, not value records.
    return expected.transition().equals(actual.transition())
        && expected.candidate().equals(actual.candidate())
        && expected.reservation().equals(actual.reservation())
        && Objects.equals(expected.orphanCleanupId(), actual.orphanCleanupId())
        && left.bindingDecisionId().equals(right.bindingDecisionId())
        && left.leaseEvidenceJson().equals(right.leaseEvidenceJson())
        && left.leaseSha256().equals(right.leaseSha256())
        && left.requestId().equals(right.requestId())
        && left.leaseId().equals(right.leaseId())
        && left.leaseFence().equals(right.leaseFence())
        && left.candidate().equals(right.candidate())
        && left.bindingGeneration().equals(right.bindingGeneration())
        && Objects.equals(left.expectedOldBindingGeneration(), right.expectedOldBindingGeneration())
        && Objects.equals(left.resumeEpisodeId(), right.resumeEpisodeId())
        && left.targetEvidence().equals(right.targetEvidence());
  }

  /** Verifies the issuer-owned fields of the materialized bridge in the current cohort. */
  private static void requireMaterializedBridgeCaptured(DSLContext dsl, UUID transitionId) {
    String exactRow =
        dsl.fetchSingle(
                """
                SELECT (to_jsonb(g) - array_remove(ARRAY[
                    CASE WHEN entity_created_origin IS NULL THEN 'entity_created_origin' END,
                    CASE WHEN world_source_kind = 'HUMAN_CAPTURE' THEN 'world_source_kind' END
                  ], NULL) - 'movement_placement_request')::text
                FROM game_session_canonical_binding_region_bridge_obligation g
                WHERE transition_id = ? AND bridge_operation_id IS NOT NULL
                """,
                transitionId)
            .get(0, String.class);
    java.math.BigDecimal revision =
        dsl.fetchSingle(
                "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                    + " WHERE singleton_id = 1")
            .get(0, java.math.BigDecimal.class);
    var captured =
        dsl
            .fetch(
                CanonicalGameplayIssuerCohortSql.cohortSql(),
                CanonicalGameplayIssuerCohortSql.cohortBindings(
                    GameSessionAccountDelegationProfile.ISSUER, revision))
            .stream()
            .filter(row ->
                "REGION_OBLIGATION".equals(row.get("source_kind", String.class))
                    && transitionId.toString().equals(row.get("source_key", String.class)))
            .toList();
    if (captured.size() != 1
        || !Objects.equals(exactRow, captured.getFirst().get("source_row_json", String.class))) {
      throw new IllegalStateException("Issuer cohort omitted materialized region bridge evidence");
    }
  }

  /**
   * Carries a controlled definitive Account abort through the actual repository after a real
   * PostgreSQL/Redis bridge ACK, then proves exact cleanup retry/read preserves that ACK without
   * promoting the candidate or claiming cleanup completion.
   */
  public static AccountAbortProof abortAfterBridge(DSLContext dsl, Proof bridgeProof) {
    var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
    var before = inventory.readFirstNewAdmissionAbortSource(bridgeProof.transitionId());
    Record acknowledgedBefore =
        dsl.fetchOne(
            "SELECT status, inventory_revision, redis_readback_digest, acknowledged_at"
                + " FROM game_session_canonical_binding_region_bridge_obligation"
                + " WHERE transition_id = ?",
            bridgeProof.transitionId());
    if (acknowledgedBefore == null
        || !"ACKNOWLEDGED".equals(acknowledgedBefore.get("status", String.class))
        || !bridgeProof
            .acknowledgedInventoryRevision()
            .equals(
                new BigInteger(
                    Objects.requireNonNull(
                            acknowledgedBefore.get("inventory_revision"), "original ACK revision")
                        .toString()))
        || !bridgeProof
            .redisReadbackDigest()
            .equals(acknowledgedBefore.get("redis_readback_digest", String.class))) {
      throw new IllegalStateException("The exact region ACK is not the retained abort source");
    }
    String acknowledgementImageBefore =
        dsl.fetchSingle(
                "SELECT (to_jsonb(obligation) - 'inventory_revision')::text AS image"
                    + " FROM game_session_canonical_binding_region_bridge_obligation obligation"
                    + " WHERE transition_id = ?",
                bridgeProof.transitionId())
            .get("image", String.class);
    UUID cleanupId =
        UUID.nameUUIDFromBytes(
            ("controlled-region-bridge-account-abort/" + bridgeProof.transitionId())
                .getBytes(StandardCharsets.UTF_8));
    var aborted = inventory.recordFirstNewAccountAbort(before, cleanupId);
    var retrySource = inventory.readFirstNewAdmissionAbortSource(bridgeProof.transitionId());
    var retry = inventory.recordFirstNewAccountAbort(retrySource, cleanupId);
    var retained =
        inventory.readRetainedDefinitiveFirstNewAccountAbortSource(bridgeProof.transitionId());
    Record acknowledgedAfter =
        dsl.fetchOne(
            "SELECT status, inventory_revision, redis_readback_digest, acknowledged_at"
                + " FROM game_session_canonical_binding_region_bridge_obligation"
                + " WHERE transition_id = ?",
            bridgeProof.transitionId());
    Objects.requireNonNull(acknowledgedAfter, "retained region ACK row");
    String acknowledgementImageAfter =
        dsl.fetchSingle(
                "SELECT (to_jsonb(obligation) - 'inventory_revision')::text AS image"
                    + " FROM game_session_canonical_binding_region_bridge_obligation obligation"
                    + " WHERE transition_id = ?",
                bridgeProof.transitionId())
            .get("image", String.class);
    List<String> abortFailures = new ArrayList<>();
    if (!sameAbortSource(aborted, retry)) {
      abortFailures.add("abort retry changed the retained terminal result");
    }
    if (!sameAbortSource(aborted, retained)) {
      abortFailures.add("retained abort read changed the terminal result");
    }
    if (!aborted.isAccountAborted()) {
      abortFailures.add("the original Account abort is not retained");
    }
    if (!cleanupId.equals(aborted.orphanCleanupId())) {
      abortFailures.add("the abort changed its exact orphan cleanup identity");
    }
    if (aborted.candidate().lifecycle()
        != net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventoryEntry
            .Lifecycle.TERMINAL_UNRESOLVED) {
      abortFailures.add("the aborted candidate is not TERMINAL_UNRESOLVED");
    }
    if (aborted.reservation().lifecycle()
        != net.firedevops.firemud.gamesession.binding.CanonicalIssuerPartitionReservation.Lifecycle
            .RELEASE_PENDING) {
      abortFailures.add("the aborted reservation is not RELEASE_PENDING");
    }
    if (!"ACKNOWLEDGED".equals(acknowledgedAfter.get("status", String.class))) {
      abortFailures.add("the retained region ACK status changed");
    }
    if (!aborted
        .transition()
        .inventoryRevision()
        .equals(acknowledgedAfter.get("inventory_revision", BigInteger.class))) {
      abortFailures.add("the retained region ACK revision differs from the aborted transition");
    }
    if (!bridgeProof
        .redisReadbackDigest()
        .equals(acknowledgedAfter.get("redis_readback_digest", String.class))) {
      abortFailures.add("the retained region ACK Redis readback digest changed");
    }
    Instant persistedAcknowledgedAt = bridgeProof.acknowledgedAt().truncatedTo(ChronoUnit.MICROS);
    if (!persistedAcknowledgedAt.equals(
        acknowledgedAfter.get("acknowledged_at", java.time.OffsetDateTime.class).toInstant())) {
      abortFailures.add(
          "the retained region ACK timestamp changed after SQL precision normalization");
    }
    if (!acknowledgedBefore
        .get("acknowledged_at", java.time.OffsetDateTime.class)
        .equals(acknowledgedAfter.get("acknowledged_at", java.time.OffsetDateTime.class))) {
      abortFailures.add("the region ACK timestamp changed across the Account abort");
    }
    if (!acknowledgementImageBefore.equals(acknowledgementImageAfter)) {
      abortFailures.add("the retained region ACK row image changed");
    }
    if (!aborted
        .transition()
        .inventoryRevision()
        .equals(
            new BigInteger(
                Objects.requireNonNull(
                        acknowledgedAfter.get("inventory_revision"), "retained ACK revision")
                    .toString()))) {
      abortFailures.add(
          "the retained region ACK revision changed in its SQL numeric representation");
    }
    if (aborted.transition().status()
        != net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot
            .Status.ABORTED) {
      abortFailures.add("the aborted transition does not remain ABORTED");
    }
    if (!abortFailures.isEmpty()) {
      throw new IllegalStateException(
          "Definitive Account abort composition failed: " + String.join("; ", abortFailures));
    }
    return new AccountAbortProof(
        bridgeProof.transitionId(),
        cleanupId,
        before.transition().inventoryRevision(),
        aborted.transition().inventoryRevision(),
        acknowledgementImageBefore.equals(acknowledgementImageAfter),
        aborted.candidate().lifecycle().name(),
        aborted.reservation().lifecycle().name());
  }

  private static void requireExactCurrentTarget(
      CanonicalInitialPlayerLocationRequest worldRequest, CanonicalPlayableTarget target) {
    var expected = worldRequest.getExpectedTarget();
    if (!Set.of("firemud", "playable-dev").contains(target.targetNamespace())
        || !target.canonicalTenantId().toString().equals(expected.getCanonicalTenantUuid())
        || !target.realmId().toString().equals(expected.getRealmUuid())
        || !target.worldSlug().equals(expected.getWorldSlug())
        || !target.realmSlug().equals(expected.getRealmSlug())
        || !target.canonicalGameInstanceId().toString().equals(expected.getGameInstanceId())
        || target.catalogRevision() != expected.getCatalogRevision()
        || !target.canonicalVersionId().toString().equals(expected.getCanonicalVersionUuid())
        || !target
            .playableStateNamespaceId()
            .toString()
            .equals(expected.getPlayableStateNamespaceUuid())
        || !target
            .playableStateScope()
            .equals(
                expected.getPlayableStateScope()
                        == net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                            .PLAYABLE_STATE_SCOPE_SHARED
                    ? "SHARED"
                    : expected.getPlayableStateScope()
                            == net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                                .PLAYABLE_STATE_SCOPE_ISOLATED
                        ? "ISOLATED"
                        : "UNSPECIFIED")) {
      throw new IllegalArgumentException("World placement is not the exact current GS target");
    }
  }

  private static AccountGameplayAdmissionLeaseEvidence controlledNewBindingLease(
      CanonicalGameplayBindingIdentity identity,
      CanonicalPlayableTarget target,
      BigInteger bindingGeneration) {
    Instant now = Instant.now();
    long nowMillis = now.toEpochMilli();
    long nowSeconds = now.getEpochSecond();
    UUID requestId = UUID.randomUUID();
    UUID leaseId = UUID.randomUUID();
    String account = identity.accountId().toString();
    String tenant = identity.tenantId().toString();

    Map<String, Object> carrier = new LinkedHashMap<>();
    carrier.put("schema", AccountGameplayAdmissionLeaseEvidence.SCHEMA);
    carrier.put("schemaVersion", "1");
    carrier.put("mode", "PUBLIC_PRODUCTION");
    carrier.put("targetNamespace", target.targetNamespace());
    carrier.put(
        "callerWorkload",
        "spiffe://firemud/ns/" + target.targetNamespace() + "/sa/game-session-service");
    carrier.put("requestId", requestId.toString());
    carrier.put("leaseId", leaseId.toString());
    carrier.put("leaseFence", "1");
    carrier.put("leaseKind", "NEW_BINDING");

    Map<String, Object> scope = new LinkedHashMap<>();
    scope.put("accountId", account);
    scope.put("tenantId", tenant);
    scope.put("realmId", target.realmId().toString());
    scope.put("worldSlug", target.worldSlug());
    scope.put("realmSlug", target.realmSlug());
    scope.put("playableStateNamespaceId", target.playableStateNamespaceId().toString());
    scope.put("playableStateScope", target.playableStateScope());
    scope.put("gameInstanceId", target.canonicalGameInstanceId().toString());
    scope.put("characterId", identity.characterId().toString());
    scope.put("sessionId", identity.sessionId());
    scope.put("bindingGeneration", bindingGeneration.toString());
    scope.put("catalogRevision", Long.toString(target.catalogRevision()));
    scope.put("pointerVersion", Long.toString(target.pointerVersion()));
    scope.put("regionId", identity.regionId().toString());
    scope.put("regionEpoch", identity.regionEpoch().toString());
    carrier.put("bindingScope", scope);

    carrier.put(
        "authorityTuple",
        Map.of(
            "issuerAuthGeneration", "1",
            "accountAuthorityGeneration", "1",
            "tenantAuthorityGeneration", Map.of(tenant, "1"),
            "membershipAuthorityGeneration", Map.of(tenant, "1"),
            "privateRealmGrantVersions", List.of()));
    carrier.put("issuanceFence", "1");
    carrier.put(
        "membershipBaseline",
        Map.of(
            "membershipLifecycleState", "ACTIVE",
            "membershipVersion", Map.of(tenant, "1"),
            "membershipAuthorityGeneration", "1"));

    String prefix = "account:auth-authority:v1:";
    List<Map<String, String>> checkpoints = new ArrayList<>();
    for (var coordinate :
        List.of(
            Map.entry(prefix + "account/" + account, "0"),
            Map.entry(prefix + "issuer/" + GameSessionAccountDelegationProfile.ISSUER, "0"),
            Map.entry(prefix + "membership/" + account + "/" + tenant, "1"),
            Map.entry(prefix + "tenant/" + tenant, "1"))) {
      checkpoints.add(
          Map.of("outboxStreamKey", coordinate.getKey(), "outboxSequence", coordinate.getValue()));
    }
    checkpoints.sort(Comparator.comparing(value -> value.get("outboxStreamKey")));
    carrier.put("outboxCheckpoints", checkpoints);

    carrier.put(
        "tokenIdentityEvidence",
        Map.ofEntries(
            Map.entry("accountId", account),
            Map.entry("operationId", UUID.randomUUID().toString()),
            Map.entry("issuanceRequestId", UUID.randomUUID().toString()),
            Map.entry("tokenJti", UUID.randomUUID().toString()),
            Map.entry("tokenSHA256", "a".repeat(64)),
            Map.entry("tokenGeneration", "1"),
            Map.entry("issuanceFence", "1"),
            Map.entry("tokenIdentityFence", "1"),
            Map.entry("tokenProfile", GameSessionAccountDelegationProfile.PROFILE),
            Map.entry("issuedAt", Long.toString(nowSeconds)),
            Map.entry("notBefore", Long.toString(nowSeconds)),
            Map.entry("expiresAt", Long.toString(nowSeconds + 30))));
    carrier.put("evaluatedAt", Long.toString(nowMillis));
    carrier.put("expiresAt", Long.toString(nowMillis + 10_000L));
    return AccountGameplayAdmissionLeaseEvidence.fromCarrier(carrier);
  }

  /** Actual migration state machine over the selected controlled empty legacy cohort. */
  private static void establishActualLegacyDisposition(DSLContext dsl) {
    var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
    var migration = new CanonicalGameplayLegacyMigrationRepository(dsl, inventory);
    UUID cohortId = UUID.randomUUID();
    UUID writerFence = UUID.randomUUID();
    var storageIdentity =
        new CanonicalGameplayLegacyMigrationStorageIdentity(
            "controlled-cluster-uid",
            "controlled-namespace-uid",
            "controlled-producer-pod-uid",
            "controlled-container-id",
            "controlled-node-uid",
            "123456789",
            42L,
            "controlled-postgres-volume-uid",
            "controlled-redis-run-id",
            "controlled-redis-volume-uid");
    var fencedCohort =
        new CanonicalGameplayLegacyMigrationOwner.FencedCohort() {
          @Override
          public UUID cohortId() {
            return cohortId;
          }

          @Override
          public UUID legacyWriterFence() {
            return writerFence;
          }

          @Override
          public CanonicalGameplayLegacyMigrationStorageIdentity storageIdentity() {
            return storageIdentity;
          }

          @Override
          public void requireStillFenced(CanonicalGameplayLegacyMigrationStorageIdentity expected) {
            if (!storageIdentity.equals(expected)) {
              throw new IllegalStateException("Controlled source storage identity changed");
            }
          }
        };
    var migrated =
        new CanonicalGameplayLegacyMigrationOwner(
                migration,
                inventory,
                () -> fencedCohort,
                ignored ->
                    new CanonicalGameplayLegacyMigrationSourceSnapshot(
                        EnumSet.of(
                            Family.TENANT_SESSION_CONTEXT,
                            Family.SESSION_ALIAS_CONTEXT,
                            Family.GAMEPLAY_IDENTITY_CONTEXT,
                            Family.GAMEPLAY_NAME_CONTEXT,
                            Family.MOVEMENT_EFFECT,
                            Family.DURABLE_EFFECT),
                        List.of()),
                new CanonicalGameplayLegacyMigrationOwner.NamespaceIndexOwner() {
                  @Override
                  public void rebuildExact(
                      CanonicalGameplayLegacyMigrationOwner.FencedCohort ignoredCohort,
                      CanonicalGameplayLegacyMigrationSourceSnapshot source,
                      net.firedevops.firemud.gamesession.binding
                              .CanonicalGameplayBindingInventorySnapshot
                          canonical) {
                    requireEmptyCanonical(canonical);
                  }

                  @Override
                  public CanonicalGameplayLegacyMigrationReadback readBackExact(
                      CanonicalGameplayLegacyMigrationOwner.FencedCohort ignoredCohort,
                      net.firedevops.firemud.gamesession.binding
                              .CanonicalGameplayBindingInventorySnapshot
                          canonical) {
                    requireEmptyCanonical(canonical);
                    return new CanonicalGameplayLegacyMigrationReadback(
                        List.of(), List.of(), List.of(), List.of());
                  }
                })
            .migrate();
    if (migrated.state() != CanonicalGameplayLegacyMigrationOperation.State.VERIFIED) {
      throw new IllegalStateException("Actual legacy migration owner did not publish VERIFIED");
    }
  }

  private static void requireEmptyCanonical(
      net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventorySnapshot
          canonical) {
    if (!canonical.bindings().isEmpty()
        || !canonical.reservations().isEmpty()
        || !canonical.transitions().isEmpty()
        || !canonical.accountIndexObligations().isEmpty()
        || !canonical.issuerIndexObligations().isEmpty()
        || !canonical.regionBridgeObligations().isEmpty()) {
      throw new IllegalStateException("Controlled empty-cohort collaborator found GS state");
    }
  }

  static CanonicalGameplayRegionIncarnationSource.StableEvidence controlledStableIncarnation(
      CanonicalGameplayRegionIncarnationSource.RegionScope scope) {
    var deployment =
        new CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence(
            "controlled-region-deployment",
            "deployment-generation-1",
            List.of("node-a"),
            "redis-build-1",
            "script-registry-v1",
            "sha256:" + "a".repeat(64),
            "READY",
            "boot-1",
            "startup-1",
            "storage-generation-1",
            "aof-1");
    return CanonicalGameplayRegionIncarnationSource.StableEvidence.fromCurrentSource(
        scope,
        REGION_ATTESTATION,
        "b".repeat(64),
        deployment,
        "c".repeat(64),
        "d".repeat(64),
        true,
        "controlled-non-reset-profile-v1",
        "e".repeat(64),
        true,
        "f".repeat(64),
        true,
        "1".repeat(64));
  }

  private static List<List<String>> snapshotRegionOwnerSqlState(
      DSLContext dsl, UUID tenantId, UUID gameInstanceId, UUID regionId) {
    return List.of(
        dsl.fetch(
                "SELECT (to_jsonb(runtime_status) || jsonb_build_object('xmin', runtime_status.xmin::text))::text"
                    + " AS image"
                    + " FROM game_session_region_runtime_status runtime_status"
                    + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                    + " ORDER BY tenant_id, game_instance_id, region_id",
                tenantId,
                gameInstanceId,
                regionId)
            .getValues("image", String.class),
        dsl.fetch(
                "SELECT (to_jsonb(preparation) || jsonb_build_object('xmin', preparation.xmin::text))::text"
                    + " AS image"
                    + " FROM game_session_region_timeline_preparation preparation"
                    + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                    + " ORDER BY initialization_operation_id",
                tenantId,
                gameInstanceId,
                regionId)
            .getValues("image", String.class),
        dsl.fetch(
                "SELECT (to_jsonb(obligation) || jsonb_build_object('xmin', obligation.xmin::text))::text"
                    + " AS image"
                    + " FROM game_session_canonical_binding_region_bridge_obligation obligation"
                    + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                    + " ORDER BY transition_id",
                tenantId,
                gameInstanceId,
                regionId)
            .getValues("image", String.class),
        dsl.fetch(
                "SELECT (to_jsonb(inventory) || jsonb_build_object('xmin', inventory.xmin::text))::text"
                    + " AS image"
                    + " FROM game_session_canonical_gameplay_binding_inventory inventory"
                    + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                    + " ORDER BY binding_ref",
                tenantId,
                gameInstanceId,
                regionId)
            .getValues("image", String.class),
        dsl.fetch(
                "SELECT (to_jsonb(clock) || jsonb_build_object('xmin', clock.xmin::text))::text"
                    + " AS image"
                    + " FROM game_session_canonical_binding_inventory_clock clock"
                    + " ORDER BY singleton_id")
            .getValues("image", String.class),
        dsl.fetch(
                "SELECT (to_jsonb(transfer) || jsonb_build_object('xmin', transfer.xmin::text))::text"
                    + " AS image FROM game_session_region_owner_transfer transfer"
                    + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?"
                    + " ORDER BY transfer_id",
                tenantId,
                gameInstanceId,
                regionId)
            .getValues("image", String.class),
        // nextval is not rolled back, so a refused replacement must not consume a fence either.
        dsl.fetch(
                "SELECT last_value::text || ':' || is_called AS image"
                    + " FROM game_session_region_executor_fence_seq")
            .getValues("image", String.class));
  }

  private static List<List<String>> snapshotBridgeSqlState(
      DSLContext dsl, UUID tenantId, UUID gameInstanceId, UUID regionId, UUID transitionId) {
    List<List<String>> rows =
        new ArrayList<>(snapshotRegionOwnerSqlState(dsl, tenantId, gameInstanceId, regionId));
    for (String table :
        List.of(
            "game_session_canonical_binding_transition",
            "game_session_canonical_issuer_partition_reservation",
            "game_session_canonical_binding_account_index_obligation",
            "game_session_canonical_binding_issuer_index_obligation")) {
      rows.add(
          dsl.fetch(
                  "SELECT (to_jsonb(target) || jsonb_build_object('xmin', target.xmin::text))::text"
                      + " AS image"
                      + " FROM {0} AS target WHERE transition_id = {1} ORDER BY image",
                  DSL.name(table), DSL.val(transitionId))
              .getValues("image", String.class));
    }
    return rows;
  }

  private static void requireExpiredGrantRefusal(Runnable operation, String expectedOwnerMethod) {
    try {
      operation.run();
    } catch (IllegalStateException failure) {
      if (failedRedisGrantCheck(failure, expectedOwnerMethod)) {
        return;
      }
      throw failure;
    }
    throw new IllegalStateException("Expired grant passed " + expectedOwnerMethod);
  }

  private static Map<String, String> metadataImage(RegionRedis redis, String metaKey) {
    Map<String, String> metadata = new java.util.TreeMap<>();
    redis
        .admin()
        .hgetall(ascii(metaKey))
        .forEach((field, value) -> metadata.put(asciiString(field), asciiString(value)));
    return metadata;
  }

  private static RegionRedisState snapshotRegionRedisState(
      RegionRedis redis, byte[] leaseKey, String metaKey) {
    Map<String, String> metadata = new LinkedHashMap<>();
    redis
        .admin()
        .hgetall(ascii(metaKey))
        .forEach((field, value) -> metadata.put(asciiString(field), asciiString(value)));
    return new RegionRedisState(
        redis.admin().type(leaseKey),
        asciiString(redis.admin().get(leaseKey)),
        redis.admin().pexpiretime(leaseKey),
        Map.copyOf(metadata),
        redis.admin().pttl(ascii(metaKey)));
  }

  private static ReadPreseededActorRuntimeReferenceRequest preseededEntityRequest(
      CanonicalInitialPlayerLocationRequest request) {
    return ReadPreseededActorRuntimeReferenceRequest.newBuilder()
        .setSchemaVersion(1)
        .setAssignmentUuid(request.getAssignmentUuid())
        .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
        .setExpectedTarget(request.getExpectedTarget())
        .setCharacterUuid(request.getCharacterUuid())
        .setIntentDigest(request.getAssignmentIntentDigest())
        .build();
  }

  private static boolean failedRedisGrantCheck(IllegalStateException failure, String method) {
    StackTraceElement[] frames = failure.getStackTrace();
    String owner = CanonicalGameplayRegionLeaseRedisOwner.class.getName();
    return failure.getCause() == null
        && "Canonical Game Session region lease is unavailable".equals(failure.getMessage())
        && frames.length >= 2
        && owner.equals(frames[0].getClassName())
        && "unavailable".equals(frames[0].getMethodName())
        && owner.equals(frames[1].getClassName())
        && ("renew".equals(method)
            ? frames.length >= 3
                && "executeRenewal".equals(frames[1].getMethodName())
                && owner.equals(frames[2].getClassName())
                && method.equals(frames[2].getMethodName())
            : method.equals(frames[1].getMethodName()));
  }

  private static RegionBridgeRedisState snapshotRegionBridgeRedisState(
      RegionRedis redis, Record bridgeRow, long runtimeEntityId) {
    UUID tenantId = bridgeRow.get("tenant_id", UUID.class);
    UUID gameInstanceId = bridgeRow.get("game_instance_id", UUID.class);
    UUID regionId = bridgeRow.get("region_id", UUID.class);
    String metaKey = CanonicalGameplayRegionRedisKeys.meta(tenantId, gameInstanceId, regionId);
    Map<String, String> metadata = new LinkedHashMap<>();
    redis
        .admin()
        .hgetall(ascii(metaKey))
        .forEach((field, value) -> metadata.put(asciiString(field), asciiString(value)));
    byte[] sessionBindingKey =
        ascii(
            CanonicalGameplayRegionRedisKeys.sessionBinding(
                tenantId, gameInstanceId, regionId, runtimeEntityId));
    Map<String, String> sessionBinding = new LinkedHashMap<>();
    redis
        .admin()
        .hgetall(sessionBindingKey)
        .forEach((field, value) -> sessionBinding.put(asciiString(field), asciiString(value)));
    return new RegionBridgeRedisState(
        asciiString(redis.admin().get(regionLeaseKey(bridgeRow))),
        Map.copyOf(metadata),
        redis.admin().pexpiretime(ascii(metaKey)),
        Map.copyOf(sessionBinding),
        redis.admin().pexpiretime(sessionBindingKey));
  }

  private static byte[] regionLeaseKey(Record bridgeRow) {
    return ascii(
        CanonicalGameplayRegionRedisKeys.lease(
            bridgeRow.get("tenant_id", UUID.class),
            bridgeRow.get("game_instance_id", UUID.class),
            bridgeRow.get("region_id", UUID.class)));
  }

  private static Set<String> snapshotAccountMembers(RegionRedis redis, UUID accountId) {
    return redis.admin().smembers(ascii("session:game:index:account:" + accountId)).stream()
        .map(CanonicalGameplayRegionOwnerCompositionFixture::asciiString)
        .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
  }

  private static String accountControlImage(DSLContext dsl, UUID accountId) {
    return dsl.fetchSingle(
            "SELECT to_jsonb(control)::text AS image"
                + " FROM game_session_canonical_account_coverage_control control"
                + " WHERE account_id = ?",
            accountId)
        .get("image", String.class);
  }

  private static String asciiString(byte[] value) {
    return value == null ? null : new String(value, StandardCharsets.US_ASCII);
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static void requireWorldMovementGrant(
      CanonicalGameplayBindingIdentity identity,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      long executorFence) {
    var scope =
        new MovementCommand(
            identity.tenantId(),
            identity.gameInstanceId(),
            "current-world-movement",
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId());
    var plan =
        new CanonicalMovementPlan(
            scope.tenantId(),
            scope.gameInstanceId(),
            scope.namespaceId(),
            scope.playableStateScope(),
            scope.characterId(),
            identity.regionId(),
            identity.regionEpoch().longValueExact(),
            executorFence,
            scope.commandId(),
            1,
            0,
            2);
    installation.requireMovementExecutor(plan);
    var stale =
        new CanonicalMovementPlan(
            plan.tenantId(),
            plan.gameInstanceId(),
            plan.namespaceId(),
            plan.playableStateScope(),
            plan.characterId(),
            plan.regionId(),
            plan.regionEpoch(),
            Math.incrementExact(plan.executorFence()),
            plan.commandId(),
            plan.fromRoomId(),
            plan.fromLocationVersion(),
            plan.toRoomId());
    try {
      installation.requireMovementExecutor(stale);
    } catch (IllegalStateException expected) {
      return;
    }
    throw new IllegalStateException("Mismatched World movement executor fence was accepted");
  }

  /** Drives the same Game Session executor against the composed World owner. */
  public static MovementReceipt executeMovement(
      DSLContext dsl,
      MovementCommand command,
      Supplier<MovementRoute> planner,
      MovementWorld world) {
    var executor = new CanonicalMovementExecutor(new CanonicalMovementRootRepository(dsl));
    var receipt =
        executor.execute(
            command.actor(),
            () -> {
              var route = planner.get();
              return new CanonicalMovementPlan(
                  command.tenantId(),
                  command.gameInstanceId(),
                  command.namespaceId(),
                  command.playableStateScope(),
                  command.characterId(),
                  route.regionId(),
                  route.regionEpoch(),
                  route.executorFence(),
                  command.commandId(),
                  route.fromRoomId(),
                  route.fromLocationVersion(),
                  route.toRoomId());
            },
            new CanonicalMovementExecutor.World() {
              @Override
              public Optional<CanonicalMovementRootRepository.WorldReceipt> readReceipt(
                  CanonicalMovementRootRepository.RetainedMove move) {
                return world
                    .readReceipt(new MovementRoot(move.plan(), move.root()))
                    .map(MovementReceipt::toOwnerReceipt);
              }

              @Override
              public CanonicalMovementRootRepository.WorldReceipt commit(
                  CanonicalMovementRootRepository.RetainedMove move) {
                return world.commit(new MovementRoot(move.plan(), move.root())).toOwnerReceipt();
              }
            });
    return new MovementReceipt(
        receipt.effectId(), receipt.requestDigest(), receipt.roomId(), receipt.locationVersion());
  }

  /** Reconstructs the original plan using the command actor alone after World has moved it. */
  public static MovementRoot readMovementRoot(DSLContext dsl, MovementCommand command) {
    var retained =
        new CanonicalMovementRootRepository(dsl)
            .readRetained(command.actor())
            .orElseThrow(() -> new IllegalStateException("Retained Game Session root disappeared"));
    return new MovementRoot(retained.plan(), retained.root());
  }

  public record MovementCommand(
      UUID tenantId,
      UUID gameInstanceId,
      String commandId,
      UUID namespaceId,
      String playableStateScope,
      UUID characterId) {
    private CanonicalMovementRootRepository.CommandActor actor() {
      return new CanonicalMovementRootRepository.CommandActor(
          tenantId, gameInstanceId, commandId, namespaceId, playableStateScope, characterId);
    }
  }

  public record MovementRoute(
      UUID regionId,
      long regionEpoch,
      long executorFence,
      long fromRoomId,
      long fromLocationVersion,
      long toRoomId) {}

  public record MovementReceipt(
      UUID effectId, String requestDigest, long roomId, long locationVersion) {
    private CanonicalMovementRootRepository.WorldReceipt toOwnerReceipt() {
      return new CanonicalMovementRootRepository.WorldReceipt(
          effectId, requestDigest, roomId, locationVersion);
    }
  }

  public interface MovementWorld {
    Optional<MovementReceipt> readReceipt(MovementRoot root);

    MovementReceipt commit(MovementRoot root);
  }

  public static final class RemoteMovementWorld implements MovementWorld, AutoCloseable {
    private final CanonicalWorldMovementClient client;

    public RemoteMovementWorld(
        ServiceEndpointsProperties endpoints,
        CommonGrpcClientProperties tls,
        GrpcChannelFactory channels,
        String namespace)
        throws IOException {
      client = new CanonicalWorldMovementClient(endpoints, tls, channels, namespace);
      client.init();
    }

    public Optional<CanonicalWorldMovementRoute> readRoute(
        CanonicalInitialPlayerLocationRequest placement, UUID expectedRegion, String direction) {
      return client.readRoute(placement, expectedRegion, direction);
    }

    @Override
    public Optional<MovementReceipt> readReceipt(MovementRoot root) {
      return client.readReceipt(root.retained()).map(RemoteMovementWorld::fromOwnerReceipt);
    }

    @Override
    public MovementReceipt commit(MovementRoot root) {
      return fromOwnerReceipt(client.commit(root.retained()));
    }

    private static MovementReceipt fromOwnerReceipt(
        CanonicalMovementRootRepository.WorldReceipt receipt) {
      return new MovementReceipt(
          receipt.effectId(), receipt.requestDigest(), receipt.roomId(), receipt.locationVersion());
    }

    @Override
    public void close() throws IOException {
      client.close();
    }
  }

  public static final class MovementRoot {
    private final CanonicalMovementPlan plan;
    private final CanonicalMovementRootRepository.Root root;

    private MovementRoot(CanonicalMovementPlan plan, CanonicalMovementRootRepository.Root root) {
      this.plan = plan;
      this.root = root;
    }

    private CanonicalMovementRootRepository.RetainedMove retained() {
      return new CanonicalMovementRootRepository.RetainedMove(plan, root);
    }

    public UUID regionId() {
      return plan.regionId();
    }

    public long regionEpoch() {
      return plan.regionEpoch();
    }

    public long executorFence() {
      return plan.executorFence();
    }

    public UUID effectId() {
      return root.effectId();
    }

    public String requestDigest() {
      return root.requestDigest();
    }

    public long fromRoomId() {
      return plan.fromRoomId();
    }

    public long fromLocationVersion() {
      return plan.fromLocationVersion();
    }

    public long toRoomId() {
      return plan.toRoomId();
    }

    public boolean applied() {
      return root.applied();
    }
  }

  public record Proof(
      UUID transitionId,
      UUID sessionId,
      UUID operationalRegionId,
      UUID canonicalRegionId,
      long lifecycleEpoch,
      long lifecycleRowVersion,
      long regionEpoch,
      BigInteger executorFence,
      UUID bridgeOperationId,
      Long runtimeEntityId,
      Long entityProjectionGeneration,
      Long entityProjectionFence,
      String entityReferenceDigest,
      String worldSourceDigest,
      String redisReadbackDigest,
      BigInteger acknowledgedInventoryRevision,
      Instant acknowledgedAt,
      boolean exactLostReplyRetry) {}

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "The generated Protocol Buffers request is immutable")
  public record SecondBinding(
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalPlayableTarget currentTarget,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient,
      boolean expireBeforeBridge,
      boolean freshGrant) {
    public SecondBinding(
        CanonicalInitialPlayerLocationRequest worldRequest,
        CanonicalPlayableTarget currentTarget,
        CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
        CanonicalPreseededActorRuntimeReferenceClient entityReferenceClient) {
      this(worldRequest, currentTarget, worldRegionResolver, entityReferenceClient, false, false);
    }
  }

  public record TwoBindingProof(
      Proof first,
      Proof second,
      AccountAbortProof firstAbort,
      boolean firstTimelineProvenancePreserved,
      boolean initialMetaUnchanged,
      boolean regionLeaseStillLive,
      boolean foreignOwnerCapabilityRejectedWithoutStateChange,
      boolean expiredGrantRejectedWithoutStateChange) {}

  // Absolute lease expiry detects a renewal without failing on elapsed time.
  private record RegionRedisState(
      String leaseType,
      String leaseValue,
      long leaseExpiresAt,
      Map<String, String> metadata,
      long metadataTtlMillis) {}

  private record RegionBridgeRedisState(
      String leaseValue,
      Map<String, String> metadata,
      long metadataExpiresAt,
      Map<String, String> sessionBindingValue,
      long sessionBindingExpiresAt) {}

  public record MemberRepairProof(
      Proof regionBridge,
      CanonicalGameplayAccountMemberAcknowledgement memberAcknowledgement,
      BigInteger regionAcknowledgedInventoryRevision,
      BigInteger memberAcknowledgedInventoryRevision,
      boolean sharedRevisionPropagated,
      boolean regionAcknowledgementEvidenceUnchanged,
      boolean physicalBridgeEvidenceUnchanged,
      boolean accountMemberAddedExactly,
      boolean accountControlStatePreserved,
      boolean exactMemberRetryPreservedState) {}

  public record CompatibilityTakeoverProof(
      Proof acknowledgedBridge,
      BigInteger retainedExecutorFence,
      boolean replacementGrantInstalled,
      boolean takeoverRefused,
      String refusalMessage,
      boolean acknowledgementRowPreserved,
      boolean inventoryStatePreserved,
      boolean physicalBridgeStatePreserved) {}

  public record AccountAbortProof(
      UUID transitionId,
      UUID cleanupId,
      BigInteger acknowledgedRevision,
      BigInteger abortRevision,
      boolean exactAcknowledgementRetained,
      String candidateLifecycle,
      String reservationLifecycle) {}

  private static final class ControlledStableIncarnationSource
      implements CanonicalGameplayRegionIncarnationSource {
    @Override
    public StableEvidence readCurrent(RegionScope scope) {
      return controlledStableIncarnation(scope);
    }
  }

  static AclSetuserArgs regionOwnerPermissions(
      String password, boolean allowScriptLoad, boolean allowTime) {
    AclSetuserArgs args =
        new AclSetuserArgs()
            .reset()
            .on()
            .addPassword(password)
            .keyPattern("tick-executor-lease:*")
            .keyPattern("tick:*")
            .addCommand(CommandType.HELLO)
            .addCommand(CommandType.PING)
            .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
            .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
            .addCommand(CommandType.EVALSHA)
            .addCommand(CommandType.TYPE)
            .addCommand(CommandType.HGET)
            .addCommand(CommandType.HSET)
            .addCommand(CommandType.HLEN)
            .addCommand(CommandType.PTTL)
            .addCommand(CommandType.GET)
            .addCommand(CommandType.SET)
            .addCommand(CommandType.PEXPIRE);
    if (allowTime) args.addCommand(CommandType.TIME);
    if (allowScriptLoad) args.addCommand(CommandType.SCRIPT, CommandKeyword.LOAD);
    return args;
  }

  private static final class RegionRedis implements AutoCloseable {
    private final RedisClient administrator;
    private final RedisClient ownerClient;
    private final RedisURI ownerUri;
    private final StatefulRedisConnection<byte[], byte[]> adminConnection;
    private final RedisCommands<byte[], byte[]> admin;
    private OrdinaryGameplayRegionCustody custody;

    private RegionRedis(
        RedisClient administrator,
        RedisClient ownerClient,
        RedisURI ownerUri,
        StatefulRedisConnection<byte[], byte[]> adminConnection,
        RedisCommands<byte[], byte[]> admin) {
      this.administrator = administrator;
      this.ownerClient = ownerClient;
      this.ownerUri = ownerUri;
      this.adminConnection = adminConnection;
      this.admin = admin;
    }

    static RegionRedis open(String host, int port) {
      return open(host, port, false);
    }

    static RegionRedis openForMemberRepair(String host, int port) {
      return open(host, port, true);
    }

    private static RegionRedis open(String host, int port, boolean allowAccountMemberRepair) {
      var baseUri = RedisURI.Builder.redis(host, port).withTimeout(Duration.ofSeconds(5)).build();
      RedisClient administrator = RedisClient.create(baseUri);
      StatefulRedisConnection<byte[], byte[]> adminConnection =
          administrator.connect(ByteArrayCodec.INSTANCE);
      RedisCommands<byte[], byte[]> admin = adminConnection.sync();
      var permissions = regionOwnerPermissions(REDIS_PASSWORD, true, true);
      if (allowAccountMemberRepair) {
        permissions
            .keyPattern("session:game:index:account:*")
            .addCommand(CommandType.SADD)
            .addCommand(CommandType.SISMEMBER);
      }
      admin.aclSetuser(REDIS_PRINCIPAL, permissions);
      RedisURI ownerUri =
          RedisURI.Builder.redis(host, port)
              .withTimeout(Duration.ofSeconds(5))
              .withAuthentication(REDIS_PRINCIPAL, REDIS_PASSWORD)
              .build();
      RedisClient owner = PinnedRedisClient.create(ownerUri);
      owner.setOptions(ClientOptions.builder().autoReconnect(false).build());
      return new RegionRedis(administrator, owner, ownerUri, adminConnection, admin);
    }

    RedisClient ownerClient() {
      return ownerClient;
    }

    RedisCommands<byte[], byte[]> admin() {
      return admin;
    }

    OrdinaryGameplayRegionCustody closeWithClients(OrdinaryGameplayRegionCustody opened) {
      custody = opened;
      return opened;
    }

    @Override
    public void close() {
      if (custody != null) custody.close();
      adminConnection.close();
      ownerClient.shutdown(Duration.ZERO, Duration.ofSeconds(2));
      administrator.shutdown(Duration.ZERO, Duration.ofSeconds(2));
    }
  }
}
