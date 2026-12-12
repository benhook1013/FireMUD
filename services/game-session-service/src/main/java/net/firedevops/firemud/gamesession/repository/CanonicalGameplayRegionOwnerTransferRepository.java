package net.firedevops.firemud.gamesession.repository;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Retained normal-handoff custody. It supplies neither an execution outcome nor Account authority.
 */
final class CanonicalGameplayRegionOwnerTransferRepository
    implements CanonicalGameplayRegionOwnerTransferObservationSource {
  static final int PAGE_SIZE = 32;
  private static final String TRANSFER = "game_session_region_owner_transfer";
  private static final String ITEM = "game_session_region_owner_transfer_item";
  // Join predicates prove the four shared identity fields equal; project them only once.
  private static final String CURRENT_PROJECTION =
      "SELECT t.*,r.canonical_region_id,r.tenant_region_tag,r.lifecycle_epoch,"
          + "r.lifecycle_row_version,r.lifecycle_request_bytes,r.capture_id,r.graph_sha256,"
          + "r.preparation_input_digest,r.executor_fence,r.lease_token_correlation,"
          + "r.owner_service,r.owner_instance_id,r.paused,r.last_committed_tick_batch_id,"
          + "r.last_committed_tick_id,r.updated_at FROM ";
  private static final String PENDING =
      " FROM game_session_original_new_capacity_execution e"
          + " JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id"
          + " WHERE b.tenant_id=? AND b.game_instance_id=? AND b.region_id=?"
          + " AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED')";
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final DSLContext dsl;
  private final Clock clock;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final ThreadLocal<CanonicalGameplayOriginalNewCapacityExecutionBudget> admitted =
      new ThreadLocal<>();

  CanonicalGameplayRegionOwnerTransferRepository(
      DSLContext dsl, Clock clock, CanonicalGameplayTenantGameplayTagRepository tags) {
    this.dsl = Objects.requireNonNull(dsl);
    this.clock = Objects.requireNonNull(clock);
    this.tags = Objects.requireNonNull(tags);
  }

  <T> T within(
      long deadline, Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> work) {
    noSql();
    var current = admitted.get();
    if (current != null) {
      if (deadline < current.absoluteDeadlineMillis()) throw unavailable();
      current.check();
      return work.apply(current);
    }
    return within(OperationDeadline.start(clock, deadline), work);
  }

  <T> T within(
      OperationDeadline deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> work) {
    return within(clock, deadline, work);
  }

  private <T> T within(
      Clock budgetClock,
      OperationDeadline deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> work) {
    noSql();
    if (admitted.get() != null) throw unavailable();
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
        budgetClock, deadline, budget -> withinAdmitted(budget, work), null);
  }

  <T> T withinAdmitted(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> work) {
    noSql();
    if (admitted.get() != null) throw unavailable();
    budget.check();
    admitted.set(budget);
    try {
      return work.apply(budget);
    } finally {
      admitted.remove();
    }
  }

  @Override
  public <T> T withinObservation(
      Clock observationClock,
      long deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> observation) {
    return within(
        observationClock, OperationDeadline.start(observationClock, deadline), observation);
  }

  DSLContext sql() {
    return budget().sql(dsl);
  }

  DSLContext sqlWithObservationCommitGuard(OperationDeadline freshness) {
    return budget().sqlWithCommitGuard(dsl, () -> requireLiveObservation(freshness));
  }

  private CanonicalGameplayOriginalNewCapacityExecutionBudget budget() {
    var budget = admitted.get();
    if (budget == null) throw unavailable();
    return budget;
  }

  long nowMillis() {
    return clock.millis();
  }

  CanonicalGameplayTenantGameplayTagRepository.Assignment assignmentForOrigin(
      DSLContext tx, UUID transitionId) {
    return tags.withCapacityExecutionDsl(tx).assignmentForRetainedCapacityExecution(transitionId);
  }

  /** Reads retained origin topology inside a protected read-only observation transaction. */
  CanonicalGameplayTenantGameplayTagRepository.Assignment readAssignmentForOrigin(
      DSLContext tx, UUID transitionId) {
    return tags.readAssignmentForRetainedCapacityExecution(tx, transitionId);
  }

  /** Reserve the actual successor once. An uncertain Redis CAS cannot be retargeted on retry. */
  void prepareSuccessor(UUID transferId, String owner, String lease) {
    if (owner == null
        || !owner.matches("[A-Za-z0-9._:-]{1,120}")
        || lease == null
        || !lease.matches("[0-9a-f]{64}")) throw unavailable();
    sql()
        .transaction(
            configuration -> {
              var tx = DSL.using(configuration);
              Record transfer = current(tx, transferId, true);
              String retainedOwner = transfer.get("successor_owner_id", String.class);
              if (retainedOwner != null) {
                if (!owner.equals(retainedOwner)
                    || !lease.equals(transfer.get("successor_lease_correlation", String.class)))
                  throw unavailable();
                return;
              }
              long fence =
                  tx.fetchSingle("SELECT nextval('game_session_region_executor_fence_seq')")
                      .get(0, Long.class);
              if (fence <= transfer.get("old_owner_fence", Long.class)) throw unavailable();
              if (tx.execute(
                      "UPDATE "
                          + TRANSFER
                          + " SET successor_owner_id=?,successor_owner_fence=?,successor_lease_correlation=?"
                          + " WHERE transfer_id=? AND successor_owner_id IS NULL",
                      owner,
                      fence,
                      lease,
                      transferId)
                  != 1) throw unavailable();
            });
  }

  /**
   * Pins the captured original or the exact original whose transition became terminal before
   * capture. Neither path creates a transfer, an inventory item or provisional admission authority.
   */
  FrozenOriginal frozenOriginal(UUID transitionId) {
    noSql();
    return readProtected(budget(), transaction -> readFrozenOriginal(transaction, transitionId));
  }

  private FrozenOriginal readFrozenOriginal(DSLContext tx, UUID transitionId) {
    var rows =
        tx.fetch(
            "SELECT i.transfer_id,i.target_ordinal,i.execution_digest,e.status,e.capacity_rearm_fence,"
                + "e.status IN ('INSTALL_DISPATCHED','AUTHORIZED') AS unresolved,"
                + "(c.status='COMMITTED' AND c.original_new_final_session_sha256 IS NOT NULL"
                + " AND c.original_new_capacity_execution_digest=e.execution_digest) AS exact_commit FROM "
                + ITEM
                + " i JOIN "
                + TRANSFER
                + " t ON t.transfer_id=i.transfer_id"
                + " JOIN game_session_original_new_capacity_execution e ON e.execution_digest=i.execution_digest"
                + " JOIN game_session_canonical_binding_transition c ON c.transition_id=e.transition_id"
                + " WHERE e.transition_id=? AND t.state='FROZEN'"
                + " ORDER BY unresolved DESC,(e.status='COMMITTED') DESC,"
                + "e.capacity_rearm_fence DESC,i.execution_digest LIMIT 2",
            transitionId);
    if (!rows.isEmpty()) {
      var row = requireUniqueFrozenExecution(rows, false);
      UUID id = row.get("transfer_id", UUID.class);
      Record transfer = current(tx, id, false);
      var item =
          loadItem(
              tx,
              transfer,
              row.get("target_ordinal", Long.class),
              row.get("execution_digest", String.class));
      return new FrozenOriginal(id, item.execution().digest(), item.candidate());
    }

    // An Account abort changes the transition, not its capacity outcome. An unresolved execution
    // still belongs to the normal capture and fencing pass when this transfer resumes.
    var terminalRows =
        tx.fetch(
            "SELECT t.transfer_id,e.execution_digest,e.canonical_execution,"
                + "e.selected_owner_id,e.selected_owner_fence,e.status,e.capacity_rearm_fence,"
                + "e.status IN ('INSTALL_DISPATCHED','AUTHORIZED') AS unresolved,"
                + "c.original_new_candidate_bytes,c.original_new_candidate_digest"
                + " FROM game_session_canonical_binding_transition c"
                + " JOIN game_session_original_new_capacity_execution e ON e.transition_id=c.transition_id"
                + " AND e.tenant_id=c.tenant_id AND e.request_id=c.admission_request_id"
                + " AND e.admission_id=c.transition_id"
                + " JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=c.transition_id"
                + " JOIN "
                + TRANSFER
                + " t ON t.tenant_id=b.tenant_id AND t.game_instance_id=b.game_instance_id"
                + " AND t.region_id=b.region_id AND t.region_epoch=b.region_epoch"
                + " WHERE c.transition_id=? AND t.state='FROZEN'"
                + " AND e.selected_owner_fence<=t.old_owner_fence"
                + " AND c.original_new_candidate_state='READBACK_CONFIRMED'"
                + " AND ((c.status='COMMITTED' AND e.status='COMMITTED'"
                + " AND e.execution_digest=c.original_new_capacity_execution_digest"
                + " AND c.original_new_final_session_sha256 IS NOT NULL)"
                + " OR (c.status='ABORTED' AND c.admission_orphan_cleanup_id IS NOT NULL"
                + " AND c.original_new_final_session_sha256 IS NULL"
                + " AND e.status IN ('INSTALL_DISPATCHED','AUTHORIZED','CLOSED')))"
                + " ORDER BY unresolved DESC,e.capacity_rearm_fence DESC,e.execution_digest LIMIT 2",
            transitionId);
    if (terminalRows.isEmpty()) return null;
    var row = requireUniqueFrozenExecution(terminalRows, true);
    UUID id = row.get("transfer_id", UUID.class);
    var transfer = current(tx, id, false);
    byte[] candidateBytes = row.get("original_new_candidate_bytes", byte[].class);
    var candidate = CanonicalGameplayOriginalNewCandidate.parseCanonical(candidateBytes);
    var execution = decode(row.get("canonical_execution", byte[].class));
    String candidateDigest = digest(candidateBytes);
    var binding = candidate.bindingIdentity();
    if (!candidate.bindingDecisionId().equals(transitionId)
        || !execution.transitionId().equals(transitionId)
        || !execution.digest().equals(row.get("execution_digest", String.class))
        || !execution.candidateDigest().equals(candidateDigest)
        || !candidateDigest.equals(row.get("original_new_candidate_digest", String.class))
        || !execution
            .request()
            .identity()
            .requestId()
            .toString()
            .equals(candidate.leaseEvidence().carrier().get("requestId"))
        || !execution.selectedOwnerId().equals(row.get("selected_owner_id", String.class))
        || execution.selectedOwnerFence() != row.get("selected_owner_fence", Long.class)
        || execution.request().capacityRearmFence() != row.get("capacity_rearm_fence", Long.class)
        || execution.selectedOwnerFence() > transfer.get("old_owner_fence", Long.class)
        || !binding.tenantId().equals(transfer.get("tenant_id", UUID.class))
        || !binding.gameInstanceId().equals(transfer.get("game_instance_id", UUID.class))
        || !binding.regionId().equals(transfer.get("region_id", UUID.class))
        || binding.regionEpoch().longValueExact() != transfer.get("region_epoch", Long.class))
      throw unavailable();
    requireExecutionPlayerBinding(execution, candidate);
    return new FrozenOriginal(id, execution.digest(), candidate);
  }

  private static Record requireUniqueFrozenExecution(
      List<Record> orderedRows, boolean terminalLookup) {
    var first = orderedRows.getFirst();
    boolean exactCommit =
        !terminalLookup && Boolean.TRUE.equals(first.get("exact_commit", Boolean.class));
    if (!terminalLookup && "COMMITTED".equals(first.get("status", String.class)) && !exactCommit) {
      throw unavailable();
    }
    // An unresolved execution or an exact commit takes precedence over earlier closure evidence.
    // With only retained closures after an abort, the latest rearm supplies the original topology.
    if (orderedRows.size() > 1) {
      var next = orderedRows.get(1);
      boolean eligible =
          Boolean.TRUE.equals(first.get("unresolved", Boolean.class))
              || exactCommit
              || (terminalLookup && "CLOSED".equals(first.get("status", String.class)));
      if (!eligible
          || !"CLOSED".equals(next.get("status", String.class))
          || !first.get("transfer_id", UUID.class).equals(next.get("transfer_id", UUID.class))
          || first.get("capacity_rearm_fence", Long.class)
              <= next.get("capacity_rearm_fence", Long.class)) {
        throw unavailable();
      }
    }
    return first;
  }

  /** Revalidate a pinned continuation without creating a replacement transfer intent. */
  void requireFrozenOriginal(
      FrozenOriginal original,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    noSql();
    sql()
        .transaction(configuration -> {
          var tx = DSL.using(configuration);
          // requireOldOwner already locks inventory before region. Keep the transfer lock and
          // retained tag validation in this same transaction without reacquiring inventory.
          requireOldOwner(tx, source, prior);
          var row = readCurrentTransfer(tx, original.transferId(), true);
          if (!sourceDigest(source, prior).equals(row.get("source_digest", String.class))
              || !original.equals(readFrozenOriginal(tx, original.candidate().bindingDecisionId())))
            throw unavailable();
        });
  }

  UUID begin(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    return begin(source, prior, null);
  }

  UUID begin(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      Runnable requireCurrentSuccessorGrant) {
    noSql();
    String sourceDigest = sourceDigest(source, prior);
    DSLContext freezeSql =
        requireCurrentSuccessorGrant == null
            ? sql()
            : budget().sqlWithCommitGuard(dsl, requireCurrentSuccessorGrant);
    return freezeSql.transactionResult(configuration -> {
      var tx = DSL.using(configuration);
      tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
      requireOldOwner(tx, source, prior);
      Record old =
          tx.fetchOne(
              "SELECT * FROM " + TRANSFER + " WHERE old_owner_fence=?",
              prior.executorFence().longValueExact());
      if (old != null) {
        if (!sourceDigest.equals(old.get("source_digest", String.class))
            || !"FROZEN".equals(old.get("state", String.class))) throw unavailable();
        return old.get("transfer_id", UUID.class);
      }
      if (!exists(
              tx, "SELECT 1" + PENDING, source.tenantId(), source.gameInstanceId(), source.regionId())
          && !CanonicalGameplayCapacityOriginTransferRepository.pending(
              tx, source.tenantId(), source.gameInstanceId(), source.regionId())) return null;
      UUID id = UUID.randomUUID();
      String intentDigest = digest(bytes("region-owner-transfer/v1/" + id + "/" + sourceDigest));
      if (tx.execute(
              "INSERT INTO "
                  + TRANSFER
                  + " (transfer_id,tenant_id,game_instance_id,region_id,region_epoch,old_owner_id,old_owner_fence,old_lease_correlation,source_digest,intent_digest,state)"
                  + " VALUES (?,?,?,?,?,?,?,?,?,?,'FROZEN')",
              id,
              source.tenantId(),
              source.gameInstanceId(),
              source.regionId(),
              prior.regionEpoch(),
              prior.ownerInstanceId(),
              prior.executorFence().longValueExact(),
              prior.leaseTokenCorrelation(),
              sourceDigest,
              intentDigest)
          != 1) throw unavailable();
      return id;
    });
  }

  /** Inserts only a new intent; a prior FROZEN row must use its process-private continuation. */
  UUID beginNew(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    noSql();
    Objects.requireNonNull(transferId, "transferId");
    String sourceDigest = sourceDigest(source, prior);
    return sql()
        .transactionResult(
            configuration -> {
              var tx = DSL.using(configuration);
              requireOldOwner(tx, source, prior);
              Record old =
                  tx.fetchOne(
                      "SELECT transfer_id FROM " + TRANSFER + " WHERE old_owner_fence=?",
                      prior.executorFence().longValueExact());
              if (old != null) throw unavailable();
              if (!exists(
                      tx,
                      "SELECT 1" + PENDING,
                      source.tenantId(),
                      source.gameInstanceId(),
                      source.regionId())
                  && !CanonicalGameplayCapacityOriginTransferRepository.pending(
                      tx, source.tenantId(), source.gameInstanceId(), source.regionId()))
                return null;
              String intentDigest =
                  digest(bytes("region-owner-transfer/v1/" + transferId + "/" + sourceDigest));
              if (tx.execute(
                      "INSERT INTO "
                          + TRANSFER
                          + " (transfer_id,tenant_id,game_instance_id,region_id,region_epoch,old_owner_id,old_owner_fence,old_lease_correlation,source_digest,intent_digest,state) VALUES (?,?,?,?,?,?,?,?,?,?,'FROZEN')",
                      transferId,
                      source.tenantId(),
                      source.gameInstanceId(),
                      source.regionId(),
                      prior.regionEpoch(),
                      prior.ownerInstanceId(),
                      prior.executorFence().longValueExact(),
                      prior.leaseTokenCorrelation(),
                      sourceDigest,
                      intentDigest)
                  != 1) throw unavailable();
              return transferId;
            });
  }

  /**
   * Finds only the exact current frozen intent; unlike begin, this path never inserts one.
   * Protected-incarnation identity is requalified from physical reads during advance; the lease
   * owner's stable-evidence digest uses a different canonical domain from that retained digest.
   */
  UUID frozenIntent(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String expectedSuccessorOwner,
      String expectedSuccessorLeaseCorrelation) {
    noSql();
    return sql()
        .transactionResult(
            configuration -> {
              var tx = DSL.using(configuration);
              requireOldOwner(tx, source, prior);
              Record candidate =
                  tx.fetchOne(
                      "SELECT transfer_id FROM " + TRANSFER + " WHERE old_owner_fence=?",
                      prior.executorFence().longValueExact());
              if (candidate == null) throw unavailable();
              UUID transferId = candidate.get("transfer_id", UUID.class);
              Record frozen = current(tx, transferId, true);
              if (!matchesFrozenIntent(
                  frozen, source, prior, expectedSuccessorOwner, expectedSuccessorLeaseCorrelation))
                throw unavailable();
              return transferId;
            });
  }

  /** Read-only fresh-entry guard: an existing frozen intent cannot be adopted by a new grant. */
  boolean hasFrozenIntent(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    noSql();
    return sql()
        .transactionResult(
            configuration -> {
              var tx = DSL.using(configuration);
              requireOldOwner(tx, source, prior);
              Record candidate =
                  tx.fetchOne(
                      "SELECT transfer_id FROM " + TRANSFER + " WHERE old_owner_fence=?",
                      prior.executorFence().longValueExact());
              if (candidate == null) return false;
              UUID transferId = candidate.get("transfer_id", UUID.class);
              Record frozen = current(tx, transferId, true);
              if (!matchesFrozenIntent(frozen, source, prior, null, null)) throw unavailable();
              return true;
            });
  }

  /** Allows the legacy exact-original continuation only while no successor has been reserved. */
  void requireUnreservedFrozenIntent(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    noSql();
    sql()
        .transaction(
            configuration -> {
              var tx = DSL.using(configuration);
              requireOldOwner(tx, source, prior);
              Record frozen = current(tx, transferId, true);
              if (!matchesFrozenIntent(frozen, source, prior, null, null)
                  || frozen.get("successor_owner_id", String.class) != null
                  || frozen.get("successor_owner_fence", Long.class) != null
                  || frozen.get("successor_lease_correlation", String.class) != null)
                throw unavailable();
            });
  }

  /**
   * Rechecks a known intent against the unchanged predecessor and exact frozen source. The
   * subsequent advance/install path performs protected-incarnation requalification.
   */
  void requireFrozenIntent(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String expectedSuccessorOwner,
      String expectedSuccessorLeaseCorrelation) {
    noSql();
    sql()
        .transaction(
            configuration -> {
              var tx = DSL.using(configuration);
              requireOldOwner(tx, source, prior);
              Record frozen = current(tx, transferId, true);
              if (!matchesFrozenIntent(
                  frozen, source, prior, expectedSuccessorOwner, expectedSuccessorLeaseCorrelation))
                throw unavailable();
            });
  }

  private static boolean matchesFrozenIntent(
      Record frozen,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String expectedSuccessorOwner,
      String expectedSuccessorLeaseCorrelation) {
    String retainedSuccessorOwner = frozen.get("successor_owner_id", String.class);
    String retainedSuccessorLease = frozen.get("successor_lease_correlation", String.class);
    return sourceDigest(source, prior).equals(frozen.get("source_digest", String.class))
        && (retainedSuccessorOwner == null
            || expectedSuccessorOwner == null && expectedSuccessorLeaseCorrelation == null
            || Objects.equals(expectedSuccessorOwner, retainedSuccessorOwner)
                && Objects.equals(expectedSuccessorLeaseCorrelation, retainedSuccessorLease));
  }

  /**
   * One bounded enrollment step. The final anti-join, not a cursor or page size, proves
   * completeness.
   */
  List<Item> capture(UUID transferId) {
    noSql();
    sql()
        .transaction(configuration -> {
          var tx = DSL.using(configuration);
          Record transfer = current(tx, transferId, true);
          var rows =
              tx.fetch(
                  "SELECT DISTINCT e.execution_digest"
                      + PENDING
                      + " AND NOT EXISTS (SELECT 1 FROM "
                      + ITEM
                      + " i WHERE i.transfer_id=? AND i.execution_digest=e.execution_digest)"
                      + " ORDER BY e.execution_digest LIMIT ?",
                  transfer.get("tenant_id", UUID.class),
                  transfer.get("game_instance_id", UUID.class),
                  transfer.get("region_id", UUID.class),
                  transferId,
                  PAGE_SIZE);
          long ordinal =
              tx.fetchSingle(
                      "SELECT coalesce(max(target_ordinal),-1) FROM "
                          + ITEM
                          + " WHERE transfer_id=?",
                      transferId)
                  .get(0, Long.class);
          for (Record row : rows) {
            String executionDigest = row.get("execution_digest", String.class);
            // The actual retained execution and original candidate, never a caller selector.
            Record retained =
                tx.fetchSingle(
                    "SELECT e.canonical_execution,e.tenant_gameplay_tag,b.entity_workload_namespace"
                        + " FROM game_session_original_new_capacity_execution e"
                        + " JOIN game_session_canonical_binding_region_bridge_obligation b"
                        + " ON b.transition_id=e.transition_id WHERE e.execution_digest=?",
                    executionDigest);
            var execution = decode(retained.get("canonical_execution", byte[].class));
            ordinal = Math.incrementExact(ordinal);
            String tag = retained.get("tenant_gameplay_tag", String.class);
            String namespace = retained.get("entity_workload_namespace", String.class);
            if (!execution.request().targetNamespace().equals(namespace)) throw unavailable();
            int allocation =
                tags.requireRetainedAllocation(
                    tx, execution.request().identity().tenantId(), tag, namespace);
            tx.execute(
                "INSERT INTO "
                    + ITEM
                    + " (transfer_id,target_ordinal,execution_digest,canonical_execution,candidate_digest,tenant_gameplay_tag,workload_namespace,allocation_version) VALUES (?,?,?,?,?,?,?,?)",
                transferId,
                ordinal,
                executionDigest,
                execution.canonicalBytes(),
                execution.candidateDigest(),
                tag,
                namespace,
                allocation);
          }
        });
    return readPage(
        tx -> observationCurrent(tx, transferId),
        tx ->
            tx.fetch(
                "SELECT target_ordinal,execution_digest FROM "
                    + ITEM
                    + " WHERE transfer_id=? AND fence_readback IS NULL ORDER BY target_ordinal LIMIT ?",
                transferId,
                PAGE_SIZE));
  }

  List<Item> page(UUID transferId, long afterOrdinal) {
    return readOrdinalPage(transferId, afterOrdinal, tx -> current(tx, transferId, false));
  }

  List<Item> completedPage(UUID transferId, long afterOrdinal) {
    return readOrdinalPage(transferId, afterOrdinal, tx -> requireCompleted(tx, transferId));
  }

  CompletedTransfer completedSuccessor(UUID transferId, String ownerInstance, String correlation) {
    Record completed = requireCompleted(transferId);
    var status = CanonicalGameplayRegionRuntimeStatusRepository.toStatus(completed);
    if (status.paused()
        || !ownerInstance.equals(status.ownerInstanceId())
        || !correlation.equals(status.leaseTokenCorrelation())) throw unavailable();
    return new CompletedTransfer(status, completed.get("incarnation_digest", String.class));
  }

  /** Requalifies the existing no-item installation path without synthesizing an observation. */
  CanonicalGameplayRegionRuntimeStatus requireTerminalOnlyCompletion(
      UUID transferId, CompletedTransfer expected, boolean allowCommittedProgress) {
    var status = expected.status();
    if (expected.incarnationDigest() != null
        || exists(sql(), "SELECT 1 FROM " + ITEM + " WHERE transfer_id=?", transferId)
        || exists(
            sql(),
            "SELECT 1 FROM game_session_capacity_origin_transfer_item WHERE transfer_id=?",
            transferId)) throw unavailable();
    Record retained = requireCompleted(transferId);
    var current = CanonicalGameplayRegionRuntimeStatusRepository.toStatus(retained);
    boolean matches =
        allowCommittedProgress ? isCurrentSuccessorStatus(status, current) : status.equals(current);
    if (retained.get("incarnation_digest") != null
        || !matches
        || exists(
            sql(),
            "SELECT 1" + PENDING + " AND e.selected_owner_fence<=?",
            status.tenantId(),
            status.gameInstanceId(),
            status.regionId(),
            retained.get("old_owner_fence", Long.class))) throw unavailable();
    return current;
  }

  private Record requireCompleted(UUID transferId) {
    return requireCompleted(sql(), transferId);
  }

  private static Record requireCompleted(DSLContext tx, UUID transferId) {
    Record completed = observationCurrent(tx, transferId);
    if (!"COMPLETED".equals(completed.get("state", String.class))) throw unavailable();
    return completed;
  }

  record CompletedTransfer(CanonicalGameplayRegionRuntimeStatus status, String incarnationDigest) {}

  static boolean isCurrentSuccessorStatus(
      CanonicalGameplayRegionRuntimeStatus expected, CanonicalGameplayRegionRuntimeStatus current) {
    return !expected.paused()
        && !current.paused()
        && sourceDigest(expected).equals(sourceDigest(current))
        && (current.lastCommittedTickId() > expected.lastCommittedTickId()
            || current.lastCommittedTickId() == expected.lastCommittedTickId()
                && Objects.equals(
                    current.lastCommittedTickBatchId(), expected.lastCommittedTickBatchId()));
  }

  private List<Item> readOrdinalPage(
      UUID transferId, long afterOrdinal, Function<DSLContext, Record> transferRead) {
    return readPage(
        transferRead,
        tx ->
            tx.fetch(
                "SELECT target_ordinal,execution_digest FROM "
                    + ITEM
                    + " WHERE transfer_id=? AND target_ordinal>? ORDER BY target_ordinal LIMIT ?",
                transferId,
                afterOrdinal,
                PAGE_SIZE));
  }

  private List<Item> readPage(
      Function<DSLContext, Record> transferRead, Function<DSLContext, List<Record>> itemsRead) {
    return readProtected(
        budget(),
        tx -> {
          Record transfer = transferRead.apply(tx);
          if (!"game-session-service".equals(transfer.get("owner_service", String.class)))
            throw unavailable();
          List<Item> result = new ArrayList<>();
          for (Record row : itemsRead.apply(tx)) {
            result.add(
                loadItem(
                    tx,
                    transfer,
                    row.get("target_ordinal", Long.class),
                    row.get("execution_digest", String.class)));
          }
          return List.copyOf(result);
        });
  }

  FenceDispatch fenceDispatch(
      Item item, CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation before) {
    var dispatchCreated = new java.util.concurrent.atomic.AtomicBoolean();
    var observationDeadline = limitToObservation(budget().deadline(), before);
    return budget()
        .sqlWithCommitGuard(
            dsl,
            () -> {
              if (dispatchCreated.get()) requireLiveObservation(observationDeadline);
            })
        .transactionResult(configuration -> {
          var tx = DSL.using(configuration);
          tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
          Record transfer = current(tx, item.transferId(), true);
          requireObservation(readCurrent(tx, item.transferId(), item.ordinal()), before);
          String incarnation = transfer.get("incarnation_digest", String.class);
          if (incarnation != null && !incarnation.equals(before.incarnationDigest()))
            throw unavailable();
          Record prior =
              tx.fetchOne(
                  "SELECT * FROM "
                      + ITEM
                      + " WHERE execution_digest=? AND fence_dispatch_id IS NOT NULL",
                  item.execution().digest());
          if (prior != null) {
            if (!before.incarnationDigest().equals(prior.get("fence_dispatch_incarnation")))
              throw unavailable();
            if (prior.get("fence_prepare_ids", UUID[].class) == null
                || !item.transferId().equals(prior.get("transfer_id", UUID.class))
                || item.ordinal() != prior.get("target_ordinal", Long.class)
                || prior.get("fence_readback", byte[].class) != null)
              return new FenceDispatch(item, null);
            return new FenceDispatch(
                item,
                prior.get("fence_dispatch_id", UUID.class),
                before.incarnationDigest(),
                prior.get("fence_prepare_seal", UUID.class),
                before.expiresAtEpochMillis(),
                observationDeadline,
                this);
          }
          if (exists(
              tx,
              "SELECT 1 FROM " + ITEM + " WHERE execution_digest=? AND fence_readback IS NOT NULL",
              item.execution().digest())) return new FenceDispatch(item, null);
          requireUnpausedPredecessor(transfer);
          if (incarnation == null
              && tx.execute(
                      "UPDATE "
                          + TRANSFER
                          + " SET incarnation_digest=? WHERE transfer_id=? AND incarnation_digest IS NULL",
                      before.incarnationDigest(),
                      item.transferId())
                  != 1) throw unavailable();
          requireLiveObservation(observationDeadline);
          UUID dispatchId = UUID.randomUUID();
          if (tx.execute(
                  "UPDATE "
                      + ITEM
                      + " SET fence_dispatch_id=?,fence_dispatch_incarnation=?,fence_prepare_ids=ARRAY[]::uuid[] WHERE transfer_id=? AND target_ordinal=? AND execution_digest=? AND fence_readback IS NULL AND fence_dispatch_id IS NULL",
                  dispatchId,
                  before.incarnationDigest(),
                  item.transferId(),
                  item.ordinal(),
                  item.execution().digest())
              != 1) throw unavailable();
          dispatchCreated.set(true);
          return new FenceDispatch(
              item,
              dispatchId,
              before.incarnationDigest(),
              null,
              before.expiresAtEpochMillis(),
              observationDeadline,
              this);
        });
  }

  /** Looks up the original forward-dispatch seal even when a later inventory inherited it. */
  static FenceDispatch retainedReceiptForReadback(DSLContext sql, Item item) {
    Record issued =
        sql.fetchOne(
            "SELECT fence_dispatch_id, fence_dispatch_incarnation, fence_prepare_ids, "
                + "fence_prepare_seal, fence_apply_issued FROM "
                + ITEM
                + " WHERE execution_digest=? AND fence_dispatch_id IS NOT NULL",
            item.execution().digest());
    if (issued == null || issued.get("fence_prepare_ids", UUID[].class) == null) return null;
    UUID nonce = issued.get("fence_prepare_seal", UUID.class);
    String incarnation = issued.get("fence_dispatch_incarnation", String.class);
    if (nonce == null
        || incarnation == null
        || !Arrays.asList(issued.get("fence_prepare_ids", UUID[].class)).contains(nonce)
        || !Boolean.TRUE.equals(issued.get("fence_apply_issued", Boolean.class))) {
      throw unavailable();
    }
    // This object has no repository: it cannot issue, seal or claim a mutation.
    return new FenceDispatch(
        item,
        issued.get("fence_dispatch_id", UUID.class),
        incarnation,
        nonce,
        Long.MAX_VALUE,
        null,
        null);
  }

  private PreparationSubmission issuePreparation(FenceDispatch dispatch, long claimCutoffNanos) {
    var nonceIssued = new java.util.concurrent.atomic.AtomicBoolean();
    return budget()
        .sqlWithCommitGuard(
            dsl,
            () -> {
              if (nonceIssued.get()) {
                requireBeforeFenceClaimCutoff(dispatch, claimCutoffNanos, null);
              }
            })
        .transactionResult(configuration -> {
          var tx = DSL.using(configuration);
          tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
          Record transfer = current(tx, dispatch.item.transferId(), true);
          Record row = lockedDispatch(tx, dispatch);
          UUID[] issued = row.get("fence_prepare_ids", UUID[].class);
          if (issued == null
              || row.get("fence_prepare_seal", UUID.class) != null
              || row.get("fence_readback", byte[].class) != null) throw unavailable();
          if (dispatch.observationExpired(clock.millis())) throw unavailable();
          if (issued.length >= 16) return null;
          requireUnpausedPredecessor(transfer);
          requireBeforeFenceClaimCutoff(dispatch, claimCutoffNanos, null);
          UUID nonce = UUID.randomUUID();
          if (tx.execute(
                  "UPDATE "
                      + ITEM
                      + " SET fence_prepare_ids=array_append(fence_prepare_ids,?::uuid) WHERE transfer_id=? AND target_ordinal=? AND fence_prepare_seal IS NULL",
                  nonce,
                  dispatch.item.transferId(),
                  dispatch.item.ordinal())
              != 1) throw unavailable();
          nonceIssued.set(true);
          // Only this acknowledged transaction creator gets the non-reconstructible one-use
          // capability.
          return new PreparationSubmission(dispatch.item, dispatch.id, nonce);
        });
  }

  private Record lockedDispatch(DSLContext tx, FenceDispatch dispatch) {
    Record row =
        tx.fetchOne(
            "SELECT * FROM " + ITEM + " WHERE transfer_id=? AND target_ordinal=? FOR UPDATE",
            dispatch.item.transferId(),
            dispatch.item.ordinal());
    if (row == null
        || !dispatch.id.equals(row.get("fence_dispatch_id", UUID.class))
        || !dispatch.incarnation.equals(row.get("fence_dispatch_incarnation", String.class)))
      throw unavailable();
    return row;
  }

  private void sealDispatch(
      FenceDispatch dispatch,
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.PreparedTransferReceipt receipt) {
    receipt.requireExact(dispatch.item.execution(), dispatch.id, dispatch.incarnation);
    var written = new java.util.concurrent.atomic.AtomicBoolean();
    budget()
        .sqlWithCommitGuard(
            dsl,
            () -> {
              if (written.get() && dispatch.observationExpired(clock.millis())) throw unavailable();
            })
        .transaction(configuration -> {
          var tx = DSL.using(configuration);
          tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
          Record transfer = current(tx, dispatch.item.transferId(), true);
          Record row = lockedDispatch(tx, dispatch);
          UUID[] issued = row.get("fence_prepare_ids", UUID[].class);
          if (issued == null || !Arrays.asList(issued).contains(receipt.nonce()))
            throw unavailable();
          UUID sealed = row.get("fence_prepare_seal", UUID.class);
          if (sealed != null) {
            if (!sealed.equals(receipt.nonce())) throw unavailable();
            return;
          }
          if (receipt.applied()
              || row.get("fence_readback", byte[].class) != null
              || dispatch.observationExpired(clock.millis())) throw unavailable();
          requireUnpausedPredecessor(transfer);
          if (tx.execute(
                  "UPDATE "
                      + ITEM
                      + " SET fence_prepare_seal=? WHERE transfer_id=? AND target_ordinal=? AND fence_prepare_seal IS NULL",
                  receipt.nonce(),
                  dispatch.item.transferId(),
                  dispatch.item.ordinal())
              != 1) throw unavailable();
          written.set(true);
        });
    dispatch.sealedNonce = receipt.nonce();
  }

  private boolean claimApply(
      FenceDispatch dispatch, long claimCutoffNanos, OperationDeadline admissionDeadline) {
    var issued = new java.util.concurrent.atomic.AtomicBoolean();
    return budget()
        .sqlWithCommitGuard(
            dsl,
            () -> {
              if (issued.get()) {
                requireBeforeFenceClaimCutoff(dispatch, claimCutoffNanos, admissionDeadline);
              }
            })
        .transactionResult(configuration -> {
          var tx = DSL.using(configuration);
          tx.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
          Record transfer = current(tx, dispatch.item.transferId(), true);
          Record row = lockedDispatch(tx, dispatch);
          if (!dispatch.sealedNonce().equals(row.get("fence_prepare_seal", UUID.class)))
            throw unavailable();
          if (Boolean.TRUE.equals(row.get("fence_apply_issued", Boolean.class))) return false;
          requireUnpausedPredecessor(transfer);
          // Check after acquiring the locks. The guarded connection checks again at commit
          // admission; once COMMIT enters the driver, an uncertain outcome stays held.
          requireBeforeFenceClaimCutoff(dispatch, claimCutoffNanos, admissionDeadline);
          if (tx.execute(
                  "UPDATE "
                      + ITEM
                      + " SET fence_apply_issued=true WHERE transfer_id=? AND target_ordinal=? AND NOT fence_apply_issued",
                  dispatch.item.transferId(),
                  dispatch.item.ordinal())
              != 1) throw unavailable();
          issued.set(true);
          // Only the acknowledged issuer may submit APPLY. Every reconstructed owner observes
          // only.
          return true;
        });
  }

  private void requireBeforeFenceClaimCutoff(
      FenceDispatch dispatch, long claimCutoffNanos, OperationDeadline admissionDeadline) {
    if (dispatch.observationExpired(clock.millis())
        || System.nanoTime() - claimCutoffNanos >= 0
        || (admissionDeadline != null && admissionDeadline.isExpiredIncludingWallCutoff(clock)))
      throw unavailable();
  }

  void retainFence(
      Item item,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.TransferFence actual,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation before,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation after) {
    var context = readCurrent(item.transferId(), item.ordinal());
    requireObservation(context, before);
    requireObservation(context, after);
    if (!before.incarnationDigest().equals(after.incarnationDigest())
        || !item.execution().digest().equals(actual.executionDigest())) throw unavailable();
    var freshness = limitToObservation(limitToObservation(budget().deadline(), before), after);
    budget()
        .sqlWithCommitGuard(dsl, () -> requireLiveObservation(freshness))
        .transaction(configuration -> {
          var tx = DSL.using(configuration);
          Record transfer = current(tx, item.transferId(), true);
          String retained = transfer.get("incarnation_digest", String.class);
          if (retained != null && !retained.equals(after.incarnationDigest())) throw unavailable();
          Record row =
              tx.fetchSingle(
                  "SELECT * FROM " + ITEM + " WHERE transfer_id=? AND target_ordinal=? FOR UPDATE",
                  item.transferId(),
                  item.ordinal());
          byte[] prior = row.get("fence_readback", byte[].class);
          if (prior != null && !Arrays.equals(prior, actual.canonicalReadback()))
            throw unavailable();
          UUID dispatchId = row.get("fence_dispatch_id", UUID.class);
          if (dispatchId != null
              && (!actual.provesDispatchEnded(dispatchId)
                  || !before.incarnationDigest().equals(row.get("fence_dispatch_incarnation"))))
            throw unavailable();
          if (exists(
              tx,
              "SELECT 1 FROM "
                  + ITEM
                  + " WHERE execution_digest=? AND fence_readback IS NOT NULL"
                  + " AND (fence_readback IS DISTINCT FROM ? OR incarnation_digest IS DISTINCT FROM ?)",
              item.execution().digest(),
              actual.canonicalReadback(),
              after.incarnationDigest())) throw unavailable();
          String beforePayload = before.payloadDigest();
          String afterPayload = after.payloadDigest();
          if (dispatchId == null && prior == null) {
            // Without this item's own dispatch, only an earlier transfer's identical receipt for
            // the same execution carries forward; otherwise a fresh dispatch must come first.
            Record earlier =
                tx.fetchOne(
                    "SELECT before_payload_digest,after_payload_digest FROM "
                        + ITEM
                        + " WHERE execution_digest=? AND transfer_id<>? AND fence_readback=?"
                        + " AND incarnation_digest=? ORDER BY transfer_id LIMIT 1",
                    item.execution().digest(),
                    item.transferId(),
                    actual.canonicalReadback(),
                    after.incarnationDigest());
            if (earlier == null) throw unavailable();
            beforePayload = earlier.get("before_payload_digest", String.class);
            afterPayload = earlier.get("after_payload_digest", String.class);
          }
          requireLiveObservation(freshness);
          tx.execute(
              "UPDATE "
                  + TRANSFER
                  + " SET incarnation_digest=? WHERE transfer_id=? AND incarnation_digest IS NULL",
              after.incarnationDigest(),
              item.transferId());
          tx.execute(
              "UPDATE "
                  + ITEM
                  + " SET fence_readback=?,incarnation_digest=?,before_payload_digest=?,after_payload_digest=? WHERE transfer_id=? AND target_ordinal=? AND fence_readback IS NULL",
              actual.canonicalReadback(),
              after.incarnationDigest(),
              beforePayload,
              afterPayload,
              item.transferId(),
              item.ordinal());
        });
  }

  /** Private capability follows a complete current physical pass over both custody families. */
  Completion qualify(
      UUID transferId,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation before,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation after,
      UUID originRound,
      String successorOwner,
      String successorLease,
      OperationDeadline inventoryFreshness) {
    if (before == null
        || after == null
        || before.ownerKind() != after.ownerKind()
        || !before.incarnationDigest().equals(after.incarnationDigest())) throw unavailable();
    var freshness = limitToObservation(limitToObservation(inventoryFreshness, before), after);
    requireLiveObservation(freshness);
    if (before.ownerKind()
        == CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.REGION_OWNER_TRANSFER) {
      requireObservation(readCurrent(transferId, before.targetOrdinal()), before);
      requireObservation(readCurrent(transferId, after.targetOrdinal()), after);
      if (!"FROZEN".equals(before.regionOwnerTransferContext().controlState())
          || !"FROZEN".equals(after.regionOwnerTransferContext().controlState()))
        throw unavailable();
    } else if (before.ownerKind()
        == CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.ORIGIN_OWNER_TRANSFER) {
      var origins = new CanonicalGameplayCapacityOriginTransferRepository(this);
      var observationBudget = budget();
      if (!origins
              .readCurrent(transferId, before.targetOrdinal(), observationBudget)
              .equals(before.originTransferContext())
          || !origins
              .readCurrent(transferId, after.targetOrdinal(), observationBudget)
              .equals(after.originTransferContext())
          || !"FROZEN".equals(before.originTransferContext().controlState())
          || !"FROZEN".equals(after.originTransferContext().controlState())) throw unavailable();
    } else throw unavailable();
    Record transfer = current(sql(), transferId, false);
    if (!before.incarnationDigest().equals(transfer.get("incarnation_digest", String.class)))
      throw unavailable();
    UUID round = transfer.get("verification_round", UUID.class);
    if (round == null
        || !Boolean.TRUE.equals(transfer.get("verification_complete", Boolean.class))
        || exists(
            sql(),
            "SELECT 1 FROM " + ITEM + " WHERE transfer_id=? AND verified_round IS DISTINCT FROM ?",
            transferId,
            round)) throw unavailable();
    requireComplete(sql(), transferId);
    CanonicalGameplayCapacityOriginTransferRepository.requireVerified(
        sql(), transferId, originRound);
    requireLiveObservation(freshness);
    if (originRound == null) {
      // With no origin custody CAS, reserve only after the read-only proof succeeds.
      prepareSuccessor(transferId, successorOwner, successorLease);
    }
    Record successor = current(sql(), transferId, false);
    Long successorFence = successor.get("successor_owner_fence", Long.class);
    if (successorFence == null
        || successorFence <= successor.get("old_owner_fence", Long.class)
        || !Objects.equals(successorOwner, successor.get("successor_owner_id", String.class))
        || !Objects.equals(
            successorLease, successor.get("successor_lease_correlation", String.class)))
      throw unavailable();
    requireLiveObservation(freshness);
    return new Completion(
        transferId,
        transfer.get("source_digest", String.class),
        after.incarnationDigest(),
        round,
        originRound,
        successorFence,
        freshness);
  }

  Completion qualifyTerminalOnly(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      CanonicalGameplayOriginalNewCapacityExecutionBudget operation) {
    DSLContext tx = sql();
    Record transfer = current(tx, transferId, false);
    String digest = sourceDigest(source, prior);
    if (!digest.equals(transfer.get("source_digest", String.class))) throw unavailable();
    requireTerminalOnly(tx, transferId, transfer);
    var freshness = operation.deadline();
    requireLiveObservation(freshness);
    return new Completion(transferId, digest, null, null, null, null, freshness);
  }

  long verificationCursor(UUID transferId) {
    Record transfer = current(sql(), transferId, false);
    requireComplete(sql(), transferId);
    if (transfer.get("verification_round") == null) {
      UUID round = UUID.randomUUID();
      sql()
          .execute(
              "UPDATE "
                  + TRANSFER
                  + " SET verification_round=?,verification_cursor=-1,verification_complete=false WHERE transfer_id=? AND verification_round IS NULL",
              round,
              transferId);
      return -1;
    }
    return transfer.get("verification_cursor", Long.class);
  }

  void retainVerification(
      Item item,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.TransferFence actual,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation before,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation after) {
    requireObservation(readCurrent(item.transferId(), item.ordinal()), before);
    requireObservation(readCurrent(item.transferId(), item.ordinal()), after);
    if (!before.incarnationDigest().equals(after.incarnationDigest())) throw unavailable();
    var freshness = limitToObservation(limitToObservation(budget().deadline(), before), after);
    budget()
        .sqlWithCommitGuard(dsl, () -> requireLiveObservation(freshness))
        .transaction(configuration -> {
          var tx = DSL.using(configuration);
          Record transfer = current(tx, item.transferId(), true);
          if (!after.incarnationDigest().equals(transfer.get("incarnation_digest", String.class)))
            throw unavailable();
          Record row =
              tx.fetchSingle(
                  "SELECT fence_readback FROM "
                      + ITEM
                      + " WHERE transfer_id=? AND target_ordinal=? FOR UPDATE",
                  item.transferId(),
                  item.ordinal());
          if (!Arrays.equals(actual.canonicalReadback(), row.get("fence_readback", byte[].class)))
            throw unavailable();
          requireLiveObservation(freshness);
          tx.execute(
              "UPDATE " + ITEM + " SET verified_round=? WHERE transfer_id=? AND target_ordinal=?",
              transfer.get("verification_round", UUID.class),
              item.transferId(),
              item.ordinal());
          tx.execute(
              "UPDATE "
                  + TRANSFER
                  + " SET verification_cursor=? WHERE transfer_id=? AND verification_cursor<?",
              item.ordinal(),
              item.transferId(),
              item.ordinal());
        });
  }

  boolean finishVerification(UUID transferId) {
    Record transfer = current(sql(), transferId, false);
    UUID round = transfer.get("verification_round", UUID.class);
    if (round == null
        || exists(
            sql(),
            "SELECT 1 FROM " + ITEM + " WHERE transfer_id=? AND verified_round IS DISTINCT FROM ?",
            transferId,
            round)) return false;
    sql()
        .execute(
            "UPDATE "
                + TRANSFER
                + " SET verification_complete=true WHERE transfer_id=? AND verification_complete=false",
            transferId);
    return true;
  }

  void requireRetainedPhysical(
      Item item, CanonicalGameplayOriginalNewCapacityExecutionOwner.TransferFence actual) {
    Record row =
        sql()
            .fetchSingle(
                "SELECT fence_readback FROM " + ITEM + " WHERE transfer_id=? AND target_ordinal=?",
                item.transferId(),
                item.ordinal());
    if (!item.execution().digest().equals(actual.executionDigest())
        || !Arrays.equals(actual.canonicalReadback(), row.get("fence_readback", byte[].class)))
      throw unavailable();
  }

  static void requireAndComplete(
      DSLContext tx,
      Completion proof,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String newOwner,
      long newFence,
      String newLease) {
    if (proof == null || !sourceDigest(source, prior).equals(proof.sourceDigest))
      throw unavailable();
    Record transfer = current(tx, proof.transferId, true);
    if (!proof.sourceDigest.equals(transfer.get("source_digest", String.class)))
      throw unavailable();
    if (proof.round == null) {
      requireTerminalOnly(tx, proof.transferId, transfer);
    } else {
      if (!proof.incarnationDigest.equals(transfer.get("incarnation_digest", String.class))
          || !proof.round.equals(transfer.get("verification_round", UUID.class))
          || !Boolean.TRUE.equals(transfer.get("verification_complete", Boolean.class)))
        throw unavailable();
      requireComplete(tx, proof.transferId);
      if (newFence != proof.reservedFence
          || !newOwner.equals(transfer.get("successor_owner_id", String.class))
          || !Objects.equals(newFence, transfer.get("successor_owner_fence", Long.class))
          || !newLease.equals(transfer.get("successor_lease_correlation", String.class)))
        throw unavailable();
      proof.requireFresh();
      CanonicalGameplayCapacityOriginTransferRepository.promote(
          tx, proof.transferId, proof.originRound, newOwner, newFence);
    }
    proof.requireFresh();
    if (tx.execute(
            "UPDATE "
                + TRANSFER
                + " SET state='COMPLETED',new_owner_id=?,new_owner_fence=?,new_lease_correlation=? WHERE transfer_id=? AND state='FROZEN'",
            newOwner,
            newFence,
            newLease,
            proof.transferId)
        != 1) throw unavailable();
  }

  private static void requireTerminalOnly(DSLContext tx, UUID transferId, Record transfer) {
    if (transfer.get("incarnation_digest") != null
        || exists(tx, "SELECT 1 FROM " + ITEM + " WHERE transfer_id=?", transferId)
        || exists(
            tx,
            "SELECT 1" + PENDING,
            transfer.get("tenant_id", UUID.class),
            transfer.get("game_instance_id", UUID.class),
            transfer.get("region_id", UUID.class))) throw unavailable();
    CanonicalGameplayCapacityOriginTransferRepository.requireVerified(tx, transferId, null);
  }

  static boolean frozen(DSLContext tx, UUID tenant, UUID game, UUID region) {
    return tx.fetchExists(
        DSL.selectOne()
            .from(DSL.table(TRANSFER))
            .where(DSL.field("tenant_id").eq(tenant))
            .and(DSL.field("game_instance_id").eq(game))
            .and(DSL.field("region_id").eq(region))
            .and(DSL.field("state").eq("FROZEN")));
  }

  /** Terminal originals need no new denial; close only the now-empty control intent atomically. */
  static void completeTerminalOnly(
      DSLContext tx,
      CanonicalGameplayRegionRuntimeStatus prior,
      String newOwner,
      long newFence,
      String newLease) {
    if (exists(tx, "SELECT 1" + PENDING, prior.tenantId(), prior.gameInstanceId(), prior.regionId())
        || CanonicalGameplayCapacityOriginTransferRepository.pending(
            tx, prior.tenantId(), prior.gameInstanceId(), prior.regionId())) throw unavailable();
    if (tx.execute(
            "UPDATE "
                + TRANSFER
                + " t SET state='COMPLETED',new_owner_id=?,new_owner_fence=?,new_lease_correlation=?"
                + " WHERE t.tenant_id=? AND t.game_instance_id=? AND t.region_id=?"
                + " AND t.old_owner_fence=? AND t.state='FROZEN' AND NOT EXISTS (SELECT 1 FROM "
                + ITEM
                + " i WHERE i.transfer_id=t.transfer_id)",
            newOwner,
            newFence,
            newLease,
            prior.tenantId(),
            prior.gameInstanceId(),
            prior.regionId(),
            prior.executorFence().longValueExact())
        != 1) throw unavailable();
  }

  public Context readCurrent(UUID transferId, long targetOrdinal) {
    return readCurrent(transferId, targetOrdinal, Long.MAX_VALUE);
  }

  public Context readCurrent(UUID transferId, long targetOrdinal, long deadline) {
    var budget = admitted.get();
    if (budget == null)
      return within(deadline, scope -> readCurrent(transferId, targetOrdinal, scope));
    if (deadline < budget.absoluteDeadlineMillis()) throw unavailable();
    return readCurrent(transferId, targetOrdinal, budget);
  }

  @Override
  public Context readCurrent(
      UUID transferId,
      long targetOrdinal,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return readProtected(budget, tx -> readCurrent(tx, transferId, targetOrdinal));
  }

  <T> T readProtected(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget, Function<DSLContext, T> read) {
    try {
      return budget
          .sql(dsl)
          .transactionResult(configuration -> {
            DSLContext transaction = DSL.using(configuration);
            transaction.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY");
            budget.boundPostgresReadTransaction(transaction);
            return read.apply(transaction);
          });
    } catch (DataAccessException failure) {
      if (!"57014".equals(failure.sqlState()) && !"25P04".equals(failure.sqlState())) throw failure;
      throw new CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException(
          "Protected transfer observation SQL was cancelled", failure);
    }
  }

  private Context readCurrent(DSLContext transaction, UUID transferId, long targetOrdinal) {
    Record transfer = observationCurrent(transaction, transferId);
    Record row =
        transaction.fetchOne(
            "SELECT execution_digest FROM " + ITEM + " WHERE transfer_id=? AND target_ordinal=?",
            transferId,
            targetOrdinal);
    if (row == null) throw unavailable();
    Item item =
        loadItem(transaction, transfer, targetOrdinal, row.get("execution_digest", String.class));
    var binding = item.candidate().bindingIdentity();
    return new Context(
        transferId,
        targetOrdinal,
        transfer.get("intent_digest", String.class),
        transfer.get("source_digest", String.class),
        transfer.get("old_owner_id", String.class),
        transfer.get("old_owner_fence", Long.class),
        binding.tenantId(),
        binding.gameInstanceId(),
        binding.regionId(),
        transfer.get("region_epoch", Long.class),
        item.execution().transitionId(),
        item.execution().request().identity().requestId(),
        binding.accountId(),
        binding.playableStateNamespaceId(),
        item.execution().digest(),
        item.execution().candidateDigest(),
        item.assignment().tenantGameplayTag(),
        item.assignment().workloadNamespace(),
        item.assignment().allocationVersion(),
        transfer.get("state", String.class),
        completionDigest(transfer));
  }

  @Override
  public CanonicalGameplayTenantGameplayTagRepository.Assignment readAssignment(
      Context context,
      CanonicalGameplayTenantGameplayTagRepository sourceTags,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return readProtected(
        budget,
        tx ->
            sourceTags.readAssignmentForRetainedCapacityExecution(
                tx, context.transitionId(), context.workloadNamespace()));
  }

  static Record observationCurrent(DSLContext tx, UUID id) {
    Record row =
        tx.fetchOne(
            CURRENT_PROJECTION
                + TRANSFER
                + " t JOIN game_session_region_runtime_status r ON r.tenant_id=t.tenant_id AND r.game_instance_id=t.game_instance_id AND r.region_id=t.region_id WHERE t.transfer_id=? AND r.region_epoch=t.region_epoch AND ((t.state='FROZEN' AND r.owner_instance_id=t.old_owner_id AND r.executor_fence=t.old_owner_fence) OR (t.state='COMPLETED' AND r.owner_instance_id=t.new_owner_id AND r.executor_fence=t.new_owner_fence AND r.lease_token_correlation=t.new_lease_correlation))",
            id);
    if (row == null) throw unavailable();
    var actual = CanonicalGameplayRegionRuntimeStatusRepository.toStatus(row);
    if (!"game-session-service".equals(actual.ownerService())) throw unavailable();
    String observed =
        sourceDigest(
            actual,
            row.get("old_owner_id", String.class),
            row.get("old_owner_fence", Long.class),
            row.get("old_lease_correlation", String.class));
    if (!observed.equals(row.get("source_digest", String.class))) throw unavailable();
    return row;
  }

  private static String completionDigest(Record transfer) {
    if (!"COMPLETED".equals(transfer.get("state", String.class))) return null;
    return digest(
        bytes(
            transfer.get("transfer_id", UUID.class)
                + "/"
                + transfer.get("new_owner_id", String.class)
                + "/"
                + transfer.get("new_owner_fence", Long.class)
                + "/"
                + transfer.get("new_lease_correlation", String.class)));
  }

  private Item loadItem(DSLContext tx, Record transfer, long ordinal, String executionDigest) {
    UUID transferId = transfer.get("transfer_id", UUID.class);
    Record row =
        tx.fetchOne(
            "SELECT e.*,t.original_new_candidate_bytes,b.entity_workload_namespace"
                + " FROM game_session_original_new_capacity_execution e"
                + " JOIN game_session_canonical_binding_transition t ON t.transition_id=e.transition_id"
                + " JOIN game_session_canonical_binding_region_bridge_obligation b"
                + " ON b.transition_id=e.transition_id WHERE e.execution_digest=?",
            executionDigest);
    if (row == null) throw unavailable();
    var candidate =
        CanonicalGameplayOriginalNewCandidate.parseCanonical(
            row.get("original_new_candidate_bytes", byte[].class));
    var execution = decode(row.get("canonical_execution", byte[].class));
    if (!execution.digest().equals(executionDigest)
        || !execution.transitionId().equals(candidate.bindingDecisionId())
        || !execution.candidateDigest().equals(digest(candidate.canonicalBytes()))
        || !execution.selectedOwnerId().equals(row.get("selected_owner_id", String.class))
        || execution.selectedOwnerFence() != row.get("selected_owner_fence", Long.class)
        || !execution.request().identity().requestId().equals(row.get("request_id", UUID.class))
        || !execution
            .request()
            .admissionAttemptId()
            .equals(row.get("admission_attempt_id", UUID.class))) throw unavailable();
    String retainedNamespace = row.get("entity_workload_namespace", String.class);
    if (!execution.request().targetNamespace().equals(retainedNamespace)) throw unavailable();
    var assignment =
        tags.readAssignmentForRetainedCapacityExecution(
            tx, execution.transitionId(), retainedNamespace);
    if (!assignment.tenantGameplayTag().equals(row.get("tenant_gameplay_tag", String.class)))
      throw unavailable();
    var binding = candidate.bindingIdentity();
    if (!binding.tenantId().equals(transfer.get("tenant_id", UUID.class))
        || !binding.gameInstanceId().equals(transfer.get("game_instance_id", UUID.class))
        || !binding.regionId().equals(transfer.get("region_id", UUID.class))
        || binding.regionEpoch().longValueExact() != transfer.get("region_epoch", Long.class)
        || execution.selectedOwnerFence() > transfer.get("old_owner_fence", Long.class))
      throw unavailable();
    Record retained =
        tx.fetchOne(
            "SELECT * FROM " + ITEM + " WHERE transfer_id=? AND target_ordinal=?",
            transferId,
            ordinal);
    if (retained == null
        || !executionDigest.equals(retained.get("execution_digest", String.class))
        || !Arrays.equals(
            execution.canonicalBytes(), retained.get("canonical_execution", byte[].class))
        || !execution.candidateDigest().equals(retained.get("candidate_digest", String.class))
        || !assignment.tenantGameplayTag().equals(retained.get("tenant_gameplay_tag", String.class))
        || !assignment.workloadNamespace().equals(retained.get("workload_namespace", String.class))
        || assignment.allocationVersion() != retained.get("allocation_version", Integer.class))
      throw unavailable();
    requireExecutionPlayerBinding(execution, candidate);
    return new Item(transferId, ordinal, execution, candidate, assignment);
  }

  private static void requireExecutionPlayerBinding(
      OriginalNewCapacityExecution execution, CanonicalGameplayOriginalNewCandidate candidate) {
    var player = (TenantCapacityAdmission.PlayerContext) execution.request().context();
    var binding = candidate.bindingIdentity();
    if (!binding.accountId().equals(player.accountId())
        || !binding.tenantId().equals(player.tenantId())
        || !binding.gameInstanceId().equals(player.gameInstanceId())
        || !binding.playableStateNamespaceId().equals(player.playableStateNamespaceId())
        || !binding.characterId().equals(player.characterId())
        || !binding.sessionId().equals(player.sessionId().toString())) throw unavailable();
  }

  /** Read only the retained predecessor for a provisional original, before item enrollment. */
  static UUID readFrozenPredecessor(DSLContext tx, UUID transitionId) {
    var id =
        tx.fetchValue(
            "SELECT t.transfer_id FROM "
                + TRANSFER
                + " t JOIN game_session_canonical_binding_region_bridge_obligation b"
                + " ON b.tenant_id=t.tenant_id AND b.game_instance_id=t.game_instance_id"
                + " AND b.region_id=t.region_id AND b.region_epoch=t.region_epoch"
                + " WHERE b.transition_id=? AND t.state='FROZEN'",
            transitionId);
    if (id == null) return null;
    var transferId = (UUID) id;
    var predecessor = current(tx, transferId, false);
    requireUnpausedPredecessor(predecessor);
    if (!predecessor
        .get("old_lease_correlation", String.class)
        .equals(predecessor.get("lease_token_correlation", String.class))) {
      throw unavailable();
    }
    return transferId;
  }

  static Record current(DSLContext tx, UUID id, boolean lock) {
    if (lock) CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
    return readCurrentTransfer(tx, id, lock);
  }

  private static Record readCurrentTransfer(DSLContext tx, UUID id, boolean lock) {
    Record row =
        tx.fetchOne(
            CURRENT_PROJECTION
                + TRANSFER
                + " t JOIN game_session_region_runtime_status r ON r.tenant_id=t.tenant_id AND r.game_instance_id=t.game_instance_id AND r.region_id=t.region_id WHERE t.transfer_id=? AND t.state='FROZEN' AND r.owner_instance_id=t.old_owner_id AND r.executor_fence=t.old_owner_fence AND r.region_epoch=t.region_epoch"
                + (lock ? " FOR UPDATE OF r,t" : ""),
            id);
    if (row == null) throw unavailable();
    if (!sourceDigest(CanonicalGameplayRegionRuntimeStatusRepository.toStatus(row))
        .equals(row.get("source_digest", String.class))) throw unavailable();
    return row;
  }

  private static void requireComplete(DSLContext tx, UUID id) {
    Record transfer = current(tx, id, false);
    boolean missing =
        exists(
            tx,
            "SELECT 1"
                + PENDING
                + " AND NOT EXISTS (SELECT 1 FROM "
                + ITEM
                + " i WHERE i.transfer_id=? AND i.execution_digest=e.execution_digest AND i.canonical_execution=e.canonical_execution AND i.fence_readback IS NOT NULL AND i.incarnation_digest=?)",
            transfer.get("tenant_id", UUID.class),
            transfer.get("game_instance_id", UUID.class),
            transfer.get("region_id", UUID.class),
            id,
            transfer.get("incarnation_digest", String.class));
    if (missing) throw unavailable();
  }

  private static void requireOldOwner(
      DSLContext tx,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
    Record row =
        tx.fetchOne(
            "SELECT * FROM game_session_region_runtime_status WHERE tenant_id=? AND game_instance_id=? AND region_id=? FOR UPDATE",
            source.tenantId(),
            source.gameInstanceId(),
            source.regionId());
    if (row == null
        || !prior.ownerInstanceId().equals(row.get("owner_instance_id", String.class))
        || prior.executorFence().longValueExact() != row.get("executor_fence", Long.class)
        || prior.regionEpoch() != row.get("region_epoch", Long.class)
        || !Arrays.equals(
            prior.lifecycleRequest().canonicalBytes(),
            row.get("lifecycle_request_bytes", byte[].class))
        || !sourceDigest(source, prior)
            .equals(sourceDigest(CanonicalGameplayRegionRuntimeStatusRepository.toStatus(row))))
      throw unavailable();
    requireUnpausedPredecessor(row);
  }

  private static void requireUnpausedPredecessor(Record row) {
    if (!Boolean.FALSE.equals(row.get("paused", Boolean.class))) throw unavailable();
  }

  static String sourceDigest(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior) {
    if (!source.tenantId().equals(prior.tenantId())
        || !source.gameInstanceId().equals(prior.gameInstanceId())
        || !source.regionId().equals(prior.regionId())
        || !source.canonicalRegionId().equals(prior.canonicalRegionId())
        || source.lifecycleEpoch() != prior.lifecycleEpoch()
        || source.lifecycleRowVersion() != prior.lifecycleRowVersion()
        || !source.captureId().equals(prior.captureId())
        || !source.graphSha256().equals(prior.graphSha256())
        || !source.preparationInputDigest().equals(prior.preparationInputDigest())
        || !CanonicalGameplayRegionRuntimeStatusRepository.sameLifecycleRequestExceptReadRequestId(
            source.lifecycleRequest(), prior.lifecycleRequest())) throw unavailable();
    return sourceDigest(prior);
  }

  private static String sourceDigest(CanonicalGameplayRegionRuntimeStatus prior) {
    return sourceDigest(
        prior,
        prior.ownerInstanceId(),
        prior.executorFence().longValueExact(),
        prior.leaseTokenCorrelation());
  }

  private static String sourceDigest(
      CanonicalGameplayRegionRuntimeStatus prior, String owner, long fence, String lease) {
    return digest(
        bytes(
            prior.tenantId()
                + "/"
                + prior.gameInstanceId()
                + "/"
                + prior.regionId()
                + "/"
                + prior.canonicalRegionId()
                + "/"
                + prior.lifecycleEpoch()
                + "/"
                + prior.lifecycleRowVersion()
                + "/"
                + Base64.getEncoder().encodeToString(prior.lifecycleRequest().canonicalBytes())
                + "/"
                + prior.captureId()
                + "/"
                + prior.graphSha256()
                + "/"
                + prior.preparationInputDigest()
                + "/"
                + prior.regionEpoch()
                + "/"
                + prior.ownerService()
                + "/"
                + owner
                + "/"
                + fence
                + "/"
                + lease));
  }

  private void requireObservation(
      Context context, CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation value) {
    long now = clock.millis();
    if (value.ownerKind()
            != CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.REGION_OWNER_TRANSFER
        || !context.equals(value.regionOwnerTransferContext())
        || now < value.issuedAtEpochMillis()
        || now >= value.expiresAtEpochMillis()
        || value.observationDeadline().isExpired()) throw unavailable();
  }

  /**
   * Strictly reconstruct the existing retained envelope; canonical re-encoding excludes alternate
   * grammars.
   */
  static OriginalNewCapacityExecution decode(byte[] canonical) {
    try {
      if (canonical == null || canonical.length == 0 || canonical.length > 1048576)
        throw unavailable();
      JsonNode node = JSON.readTree(canonical);
      byte[] payload = Base64.getDecoder().decode(node.get("canonicalAttemptPayload").textValue());
      var request = decodeRequest(payload, node.get("mutationDigest").textValue());
      var reservation =
          new TenantCapacityAdmission.Result(
              request.identity(),
              request.admissionAttemptId(),
              request.capacityRearmFence(),
              request.mutationDigest(),
              UUID.fromString(node.get("reservationId").textValue()),
              Long.parseLong(node.get("reservationFence").textValue()),
              Instant.parse(node.get("expiresAt").textValue()),
              TenantCapacityAdmission.State.RESERVED,
              node.get("snapshotIdentity").textValue(),
              node.get("evaluationIdentity").textValue());
      var result =
          new OriginalNewCapacityExecution(
              request,
              reservation,
              UUID.fromString(node.get("transitionId").textValue()),
              node.get("candidateDigest").textValue(),
              node.get("selectedOwnerId").textValue(),
              Long.parseLong(node.get("selectedOwnerFence").textValue()));
      if (!Arrays.equals(canonical, result.canonicalBytes())) throw unavailable();
      return result;
    } catch (RuntimeException invalid) {
      throw unavailable();
    }
  }

  /** Strict canonical request decoder shared by execution envelopes and positive origins. */
  static TenantCapacityAdmission.Request decodeRequest(byte[] payload, String mutationDigest) {
    try {
      if (payload == null
          || payload.length == 0
          || payload.length > CapacityAdmissionDigest.MAX_PREIMAGE_BYTES) throw unavailable();
      var parser = new Frame(payload);
      if (!"mutationDigest/v1".equals(parser.segment())) throw unavailable();
      Map<String, Object> fields = parser.fields(7, 0);
      var scope = object(fields, "scope");
      var target = object(fields, "target");
      var player = object(target, "ownerContext");
      var expected = object(fields, "expectedVersion");
      var mutation = object(fields, "mutation");
      var identity =
          new TenantCapacityAdmission.Identity(
              uuid(scope, "tenantId"), uuid(scope, "requestId"), uuid(scope, "admissionId"));
      var request =
          new TenantCapacityAdmission.Request(
              identity,
              uuid(expected, "admissionAttemptId"),
              number(expected, "capacityRearmFence"),
              text(target, "targetNamespace"),
              new TenantCapacityAdmission.PlayerContext(
                  uuid(player, "accountId"),
                  uuid(player, "tenantId"),
                  uuid(player, "playableStateNamespaceId"),
                  uuid(player, "gameInstanceId"),
                  uuid(player, "characterId"),
                  uuid(player, "sessionId"),
                  uuid(player, "realmId"),
                  uuid(player, "requestId"),
                  text(player, "playableStateScope")),
              TenantCapacityAdmission.Operation.valueOf(text(mutation, "operation")),
              shape(object(mutation, "priorShape")),
              shape(object(mutation, "requestedShape")),
              TenantCapacityAdmission.Evidence.parse(
                  Base64.getDecoder().decode(text(mutation, "accountEvidence")),
                  TenantCapacityAdmission.Owner.GAME_SESSION),
              number(mutation, "capacityDelta"),
              mutationDigest);
      if (!parser.done() || !Arrays.equals(payload, CapacityAdmissionDigest.preimage(request)))
        throw unavailable();
      request.requireCommittable();
      return request;
    } catch (RuntimeException invalid) {
      // Parser messages can contain retained values; preserve only the category and stack frames.
      var diagnostic =
          new IllegalStateException(
              "Retained execution decoding failed (" + invalid.getClass().getSimpleName() + ")");
      diagnostic.setStackTrace(invalid.getStackTrace());
      var held = unavailable();
      held.initCause(diagnostic);
      throw held;
    }
  }

  private static TenantCapacityAdmission.Shape shape(Map<String, Object> value) {
    return new TenantCapacityAdmission.Shape(
        number(value, "activeSessions"),
        number(value, "concurrentGameInstances"),
        number(value, "storageBytes"));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> object(Map<String, Object> value, String key) {
    if (!(value.get(key) instanceof Map<?, ?>)) throw unavailable();
    return (Map<String, Object>) value.get(key);
  }

  private static String text(Map<String, Object> value, String key) {
    if (!(value.get(key) instanceof String text)) throw unavailable();
    return text;
  }

  private static long number(Map<String, Object> value, String key) {
    if (!(value.get(key) instanceof Long number)) throw unavailable();
    return number;
  }

  private static UUID uuid(Map<String, Object> value, String key) {
    return UUID.fromString(text(value, key));
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static String digest(byte[] value) {
    return "sha256:" + OriginalNewCapacityExecution.sha256(value);
  }

  private static boolean exists(DSLContext tx, String query, Object... bindings) {
    return Boolean.TRUE.equals(
        tx.fetchSingle("SELECT EXISTS (" + query + ")", bindings).get(0, Boolean.class));
  }

  private static void noSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Normal region owner transfer is held");
  }

  private static final class Frame {
    private final byte[] data;
    private int offset;

    private Frame(byte[] data) {
      if (data.length > CapacityAdmissionDigest.MAX_PREIMAGE_BYTES) throw unavailable();
      this.data = data;
    }

    private String segment() {
      int start = offset;
      while (offset < data.length && data[offset] >= '0' && data[offset] <= '9') offset++;
      if (offset == start || offset >= data.length || data[offset++] != ':' || offset - start > 8)
        throw unavailable();
      int size =
          Integer.parseInt(new String(data, start, offset - start - 1, StandardCharsets.US_ASCII));
      if (size < 0
          || size > CapacityAdmissionDigest.MAX_SEGMENT_BYTES
          || size > data.length - offset) throw unavailable();
      String result = new String(data, offset, size, StandardCharsets.UTF_8);
      offset += size;
      return result;
    }

    private Map<String, Object> fields(int count, int depth) {
      if (count < 0 || count > 16 || depth > 8) throw unavailable();
      Map<String, Object> result = new LinkedHashMap<>();
      for (int index = 0; index < count; index++) {
        String name = segment(), type = segment();
        if (offset >= data.length || data[offset++] != '1') throw unavailable();
        String payload = segment();
        Object value;
        if (type.equals("object")) {
          Frame nested = new Frame(bytes(payload));
          value = nested.fields(Integer.parseInt(nested.segment()), depth + 1);
          if (!nested.done()) throw unavailable();
        } else if (type.equals("string")) value = payload;
        else if (type.equals("number") && payload.matches("0|[1-9][0-9]{0,18}"))
          value = Long.parseLong(payload);
        else throw unavailable();
        if (result.put(name, value) != null) throw unavailable();
      }
      return result;
    }

    private boolean done() {
      return offset == data.length;
    }
  }

  record FrozenOriginal(
      UUID transferId, String executionDigest, CanonicalGameplayOriginalNewCandidate candidate) {}

  record Item(
      UUID transferId,
      long ordinal,
      OriginalNewCapacityExecution execution,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayTenantGameplayTagRepository.Assignment assignment) {}

  static final class PreparationSubmission {
    private final Item item;
    private final UUID dispatch;
    private final UUID nonce;
    private boolean consumed;

    private PreparationSubmission(Item item, UUID dispatch, UUID nonce) {
      this.item = item;
      this.dispatch = dispatch;
      this.nonce = nonce;
    }

    synchronized UUID takeSubmission(Item expected, UUID expectedDispatch) {
      if (consumed || item != expected || !dispatch.equals(expectedDispatch)) throw unavailable();
      consumed = true;
      return nonce;
    }
  }

  static final class FenceDispatch {
    private final Item item;
    private final UUID id;
    private final String incarnation;
    private final CanonicalGameplayRegionOwnerTransferRepository repository;
    private final long observationExpiry;
    private final OperationDeadline observationDeadline;
    private UUID sealedNonce;
    private boolean submitted;

    private FenceDispatch(Item item, UUID id) {
      this(item, id, null, null, Long.MAX_VALUE, null, null);
    }

    private FenceDispatch(
        Item item,
        UUID id,
        String incarnation,
        UUID sealedNonce,
        long observationExpiry,
        OperationDeadline observationDeadline,
        CanonicalGameplayRegionOwnerTransferRepository repository) {
      this.item = item;
      this.id = id;
      this.incarnation = incarnation;
      this.sealedNonce = sealedNonce;
      this.observationExpiry = observationExpiry;
      this.observationDeadline = observationDeadline;
      this.repository = repository;
    }

    boolean hasReceipt(Item expected) {
      if (item != expected) throw unavailable();
      return repository != null && id != null;
    }

    UUID receiptId() {
      return id;
    }

    Item receiptItem() {
      return item;
    }

    String incarnationDigest() {
      return incarnation;
    }

    OperationDeadline observationDeadline() {
      if (observationDeadline == null) throw unavailable();
      return observationDeadline;
    }

    long observationExpiry() {
      return observationExpiry;
    }

    long remainingObservationMillis() {
      return observationDeadline == null
          ? 0
          : TimeUnit.NANOSECONDS.toMillis(observationDeadline.remainingNanos());
    }

    private boolean observationExpired(long nowMillis) {
      return nowMillis >= observationExpiry
          || observationDeadline == null
          || observationDeadline.isExpired();
    }

    boolean sealed() {
      return sealedNonce != null;
    }

    UUID sealedNonce() {
      if (sealedNonce == null) throw unavailable();
      return sealedNonce;
    }

    PreparationSubmission issuePreparation(long claimCutoffNanos) {
      if (repository == null || sealed()) throw unavailable();
      return repository.issuePreparation(this, claimCutoffNanos);
    }

    void seal(CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.PreparedTransferReceipt proof) {
      if (repository == null) throw unavailable();
      repository.sealDispatch(this, proof);
    }

    synchronized boolean claimApply(long claimCutoffNanos) {
      return claimApply(claimCutoffNanos, null);
    }

    synchronized boolean claimApply(long claimCutoffNanos, OperationDeadline admissionDeadline) {
      if (repository == null || !sealed()) throw unavailable();
      if (submitted) return false;
      submitted = true;
      return repository.claimApply(this, claimCutoffNanos, admissionDeadline);
    }

    synchronized UUID takeSubmission(Item expected) {
      if (item != expected) throw unavailable();
      if (submitted) return null;
      submitted = true;
      return id;
    }
  }

  OperationDeadline limitToObservation(
      OperationDeadline deadline,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation value) {
    return deadline
        .withLimit(value.observationDeadline())
        .withWallLimit(clock, value.expiresAtEpochMillis());
  }

  static void requireLive(OperationDeadline deadline) {
    if (deadline.isExpired()) throw unavailable();
  }

  void requireLiveObservation(OperationDeadline freshness) {
    if (freshness.isExpiredIncludingWallCutoff(clock)) throw unavailable();
  }

  final class Completion {
    private final UUID transferId;
    private final String sourceDigest;
    private final String incarnationDigest;
    private final UUID round;
    private final UUID originRound;
    private final Long reservedFence;
    private final OperationDeadline freshness;

    Long reservedFence() {
      return reservedFence;
    }

    private Completion(
        UUID transferId,
        String sourceDigest,
        String incarnationDigest,
        UUID round,
        UUID originRound,
        Long reservedFence,
        OperationDeadline freshness) {
      if (round == null
          ? incarnationDigest != null || originRound != null || reservedFence != null
          : incarnationDigest == null || reservedFence == null || reservedFence <= 0L) {
        throw unavailable();
      }
      this.transferId = transferId;
      this.sourceDigest = sourceDigest;
      this.incarnationDigest = incarnationDigest;
      this.round = round;
      this.originRound = originRound;
      this.reservedFence = reservedFence;
      this.freshness = freshness;
    }

    void requireCapturedOriginal(DSLContext transaction, FrozenOriginal original) {
      if (round == null
          || !transferId.equals(original.transferId())
          || !exists(
              transaction,
              "SELECT 1 FROM "
                  + ITEM
                  + " WHERE transfer_id=? AND execution_digest=? AND candidate_digest=?",
              transferId,
              original.executionDigest(),
              digest(original.candidate().canonicalBytes()))) {
        throw unavailable();
      }
    }

    void requireFresh() {
      requireLiveObservation(freshness);
    }
  }
}
