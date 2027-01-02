package net.firedevops.firemud.entitymanagement.health;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.common.command.HealthBatchContract;
import net.firedevops.firemud.entitymanagement.v1.HealthAllocation;
import net.firedevops.firemud.entitymanagement.v1.HealthAnswer;
import net.firedevops.firemud.entitymanagement.v1.HealthReceipt;
import net.firedevops.firemud.entitymanagement.v1.HealthTarget;
import net.firedevops.firemud.entitymanagement.v1.HealthValue;
import net.firedevops.firemud.entitymanagement.v1.SealedHealthPlan;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Entity's allocation and mutation boundary for a sealed health plan. */
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "The injected DSLContext is a shared service dependency.")
public final class RegionHealthRepository {
  private static final String REGION = "tenant_id=? AND game_instance_id=? AND region_id=?";
  private static final String BATCH = REGION + " AND batch_id=?";
  private final DSLContext db;

  public RegionHealthRepository(DSLContext db) {
    this.db = db;
  }

  public HealthAllocation allocate(SealedHealthPlan plan, RegionOwner writer) {
    var key = scope(plan, writer);
    return transaction(tx -> {
      requireWriter(tx, key, writer);
      var existing = saved(tx, key);
      if (existing == null) {
        var digest = HealthBatchContract.digest(plan);
        requireOne(
            tx.execute(
                """
                INSERT INTO entity_region_health_plan
                  (tenant_id,game_instance_id,region_id,batch_id,region_epoch,tick_id,plan,plan_digest)
                VALUES (?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """,
                key.tenant(),
                key.world(),
                key.region(),
                key.batch(),
                writer.getRegionEpoch(),
                plan.getTurn().getTickId(),
                plan.toByteArray(),
                digest.toByteArray()));
        int allocated =
            tx.execute(
                """
                INSERT INTO entity_region_health_effect
                  (tenant_id,game_instance_id,region_id,batch_id,ordinal,effect_id)
                SELECT ?,?,?,?, ordinal, uuidv7() FROM generate_series(0, ?) ordinal
                ON CONFLICT DO NOTHING
                """,
                key.tenant(),
                key.world(),
                key.region(),
                key.batch(),
                plan.getTargetsCount() - 1);
        if (allocated != plan.getTargetsCount()) throw conflict();
        existing = saved(tx, key);
      }
      return allocation(plan, existing, effects(tx, key));
    });
  }

  public HealthReceipt apply(SealedHealthPlan plan, HealthAllocation binding, RegionOwner writer) {
    var key = scope(plan, writer);
    if (!HealthBatchContract.matches(plan, binding)) throw conflict();
    return transaction(tx -> {
      requireWriter(tx, key, writer);
      var effects = effects(tx, key);
      if (!binding.equals(allocation(plan, saved(tx, key), effects))) throw conflict();
      var receipt = HealthReceipt.newBuilder().setAllocation(binding);
      boolean answered = effects.getFirst().get("answer") != null;
      for (int i = 0; i < effects.size(); i++) {
        var effect = effects.get(i);
        var answer = effect.get("answer", byte[].class);
        if ((answer != null) != answered) throw conflict();
        var id = effect.get("effect_id", UUID.class);
        receipt.addAnswers(
            answered
                ? storedAnswer(tx, key, plan, plan.getTargets(i), id, answer)
                : applyTarget(tx, key, plan, plan.getTargets(i), id));
      }
      var result = receipt.build();
      if (!HealthBatchContract.matches(plan, binding, result)) throw conflict();
      return result;
    });
  }

  private static HealthAnswer applyTarget(
      DSLContext tx, Scope key, SealedHealthPlan plan, HealthTarget target, UUID id) {
    var ns = UUID.fromString(target.getActor().getNamespaceId());
    var actor = UUID.fromString(target.getActor().getActorId());
    long delta = target.getContributionsList().stream().mapToLong(c -> c.getDelta()).sum();
    var updated =
        tx.fetchOne(
            """
            UPDATE entity_region_health_state
            SET current_hp=least(maximum_hp,greatest(minimum_hp,current_hp::bigint+?)), revision=revision+1
            WHERE tenant_id=? AND game_instance_id=? AND namespace_id=? AND actor_id=?
              AND region_id=? AND revision=?
            RETURNING current_hp, maximum_hp, revision
            """,
            delta,
            key.tenant(),
            key.world(),
            ns,
            actor,
            key.region(),
            target.getExpectedRevision());
    if (updated == null) throw conflict();
    requireOne(
        tx.execute(
            """
            INSERT INTO entity_region_health_tick_guard
              (tenant_id,game_instance_id,region_id,region_epoch,tick_id,namespace_id,actor_id,effect_id)
            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
            """,
            key.tenant(),
            key.world(),
            key.region(),
            plan.getTurn().getOwner().getRegionEpoch(),
            plan.getTurn().getTickId(),
            ns,
            actor,
            id));
    var answer =
        HealthAnswer.newBuilder()
            .setActor(target.getActor())
            .setEffectId(id.toString())
            .setValue(value(updated))
            .build();
    requireOne(
        tx.execute(
            "UPDATE entity_region_health_effect SET answer=? WHERE effect_id=? AND answer IS NULL",
            answer.toByteArray(),
            id));
    return answer;
  }

  private static HealthAnswer storedAnswer(
      DSLContext tx,
      Scope key,
      SealedHealthPlan plan,
      HealthTarget target,
      UUID id,
      byte[] answer) {
    var guarded =
        tx.fetchOne(
            """
            SELECT 1 FROM entity_region_health_tick_guard
            WHERE tenant_id=? AND game_instance_id=? AND region_id=? AND region_epoch=?
              AND tick_id=? AND namespace_id=? AND actor_id=? AND effect_id=?
            """,
            key.tenant(),
            key.world(),
            key.region(),
            plan.getTurn().getOwner().getRegionEpoch(),
            plan.getTurn().getTickId(),
            UUID.fromString(target.getActor().getNamespaceId()),
            UUID.fromString(target.getActor().getActorId()),
            id);
    if (guarded == null) throw conflict();
    try {
      return HealthAnswer.parseFrom(answer);
    } catch (InvalidProtocolBufferException invalid) {
      throw conflict();
    }
  }

  static HealthValue value(Record row) {
    return HealthValue.newBuilder()
        .setCurrent(row.get("current_hp", Integer.class))
        .setMaximum(row.get("maximum_hp", Integer.class))
        .setRevision(row.get("revision", Long.class))
        .build();
  }

  private static HealthAllocation allocation(
      SealedHealthPlan plan, Record row, List<Record> effects) {
    if (row == null || !Arrays.equals(plan.toByteArray(), row.get("plan", byte[].class)))
      throw conflict();
    var allocation =
        HealthAllocation.newBuilder()
            .setPlanDigest(ByteString.copyFrom(row.get("plan_digest", byte[].class)));
    for (var effect : effects) {
      if (effect.get("ordinal", Integer.class) != allocation.getEffectIdsCount()) throw conflict();
      allocation.addEffectIds(effect.get("effect_id", UUID.class).toString());
    }
    var result = allocation.build();
    if (!HealthBatchContract.matches(plan, result)) throw conflict();
    return result;
  }

  private static Record saved(DSLContext tx, Scope key) {
    return tx.fetchOne(
        "SELECT plan,plan_digest FROM entity_region_health_plan WHERE " + BATCH,
        key.tenant(),
        key.world(),
        key.region(),
        key.batch());
  }

  private static List<Record> effects(DSLContext tx, Scope key) {
    return tx.fetch(
        "SELECT ordinal,effect_id,answer FROM entity_region_health_effect WHERE "
            + BATCH
            + " ORDER BY ordinal",
        key.tenant(),
        key.world(),
        key.region(),
        key.batch());
  }

  private static void requireWriter(DSLContext tx, Scope key, RegionOwner writer) {
    // Use the same Entity owner installed by regional settlement. Holding the row excludes
    // takeover and serializes health transactions for this region.
    var row =
        tx.fetchOne(
            "SELECT 1 FROM entity_item_region WHERE "
                + REGION
                + " AND region_epoch=? AND owner_count=? AND executor_fence=? FOR UPDATE",
            key.tenant(),
            key.world(),
            key.region(),
            writer.getRegionEpoch(),
            writer.getOwnerCount(),
            writer.getExecutorFence());
    if (row == null)
      throw Status.FAILED_PRECONDITION.withDescription("stale health owner").asRuntimeException();
  }

  private record Scope(UUID tenant, UUID world, UUID region, UUID batch) {}

  private static Scope scope(SealedHealthPlan plan, RegionOwner writer) {
    if (!HealthBatchContract.valid(plan) || !HealthBatchContract.writerFor(plan, writer))
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    var region = writer.getRegion();
    return new Scope(
        UUID.fromString(region.getTenantId()),
        UUID.fromString(region.getGameInstanceId()),
        UUID.fromString(region.getRegionId()),
        UUID.fromString(plan.getBatchId()));
  }

  private <T> T transaction(Function<DSLContext, T> work) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Health requires its own Entity transaction");
    return db.transactionResult(cfg -> {
      var tx = cfg.dsl();
      tx.execute("SET LOCAL lock_timeout='500ms'");
      tx.execute("SET LOCAL statement_timeout='2s'");
      return work.apply(tx);
    });
  }

  private static void requireOne(int count) {
    if (count != 1) throw conflict();
  }

  private static RuntimeException conflict() {
    return Status.FAILED_PRECONDITION
        .withDescription("conflicting sealed health evidence")
        .asRuntimeException();
  }
}
