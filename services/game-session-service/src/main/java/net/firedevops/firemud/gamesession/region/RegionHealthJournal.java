package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.gamesession.region.CommandSql.lockForWork;
import static net.firedevops.firemud.gamesession.region.CommandSql.require;
import static net.firedevops.firemud.gamesession.region.CommandSql.text;
import static net.firedevops.firemud.gamesession.region.CommandSql.transaction;

import com.google.protobuf.InvalidProtocolBufferException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.HealthBatchContract;
import net.firedevops.firemud.entitymanagement.v1.HealthAllocation;
import net.firedevops.firemud.entitymanagement.v1.HealthReceipt;
import net.firedevops.firemud.entitymanagement.v1.HealthTarget;
import net.firedevops.firemud.entitymanagement.v1.SealedHealthPlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import org.jooq.DSLContext;
import org.jooq.Record;

/** Keeps an original health plan, its Entity allocation and the receipt under the batch lock. */
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "The injected DSLContext is a shared service dependency.")
final class RegionHealthJournal {
  private final DSLContext db;

  RegionHealthJournal(DSLContext db) {
    this.db = db;
  }

  Optional<Sealed> seal(
      PlanMovesRequest pick,
      PlanMovesResponse plans,
      Function<Map<String, String>, List<HealthTarget>> bindRoots) {
    return transaction(
        db,
        tx ->
            RegionBatch.seal(tx, pick, plans)
                .map(batch -> {
                  var roots =
                      tx.fetch(
                              "select command_id::text,effect_id::text from gs_region_command"
                                  + " where batch_id=?::uuid and effect_id is not null",
                              batch.id())
                          .intoMap(
                              row -> row.get(0, String.class), row -> row.get(1, String.class));
                  var plan =
                      SealedHealthPlan.newBuilder()
                          .setSchema(1)
                          .setTurn(batch.turn())
                          .setBatchId(batch.id())
                          .addAllTargets(bindRoots.apply(Map.copyOf(roots)))
                          .build();
                  require(
                      HealthBatchContract.valid(plan)
                          && plan.getTargetsList().stream()
                              .flatMap(t -> t.getContributionsList().stream())
                              .allMatch(c ->
                                  c.hasCommandRootEffectId()
                                      && roots.containsValue(c.getCommandRootEffectId())));
                  require(
                      tx.execute(
                              "update gs_command_batch set health_plan=? where batch_id=?::uuid",
                              plan.toByteArray(),
                              batch.id())
                          == 1);
                  return batch;
                }));
  }

  record Binding(
      SealedHealthPlan plan,
      Optional<HealthAllocation> allocation,
      Optional<HealthReceipt> receipt) {}

  Binding read(RegionOwner writer, String id) {
    return transaction(db, tx -> bind(tx, writer, id));
  }

  void recordAllocation(RegionOwner writer, SealedHealthPlan plan, HealthAllocation allocation) {
    transaction(
        db,
        tx -> {
          var bound = bind(tx, writer, plan.getBatchId());
          require(bound.plan().equals(plan) && HealthBatchContract.matches(plan, allocation));
          if (bound.allocation().isPresent()) {
            require(bound.allocation().orElseThrow().equals(allocation));
          } else {
            require(
                tx.execute(
                        "update gs_command_batch set health_allocation=? where batch_id=?::uuid",
                        allocation.toByteArray(),
                        plan.getBatchId())
                    == 1);
          }
          return true;
        });
  }

  @FunctionalInterface
  interface Apply {
    HealthReceipt send(SealedHealthPlan plan, HealthAllocation allocation, RegionOwner writer);
  }

  HealthReceipt dispatch(RegionOwner writer, String id, Apply apply) {
    var bound = read(writer, id);
    if (bound.receipt().isPresent()) return bound.receipt().orElseThrow();
    var allocation =
        bound
            .allocation()
            .orElseThrow(() -> new IllegalStateException("No durable Entity health allocation"));
    // Leave SQL before sending. Entity rechecks the writer and the exact allocation.
    var receipt = apply.send(bound.plan(), allocation, writer);
    recordReceipt(writer, bound.plan(), receipt);
    return receipt;
  }

  private void recordReceipt(RegionOwner writer, SealedHealthPlan plan, HealthReceipt receipt) {
    transaction(
        db,
        tx -> {
          var bound = bind(tx, writer, plan.getBatchId());
          require(
              bound.plan().equals(plan)
                  && bound
                      .allocation()
                      .filter(a -> HealthBatchContract.matches(plan, a, receipt))
                      .isPresent());
          if (bound.receipt().isPresent()) {
            require(bound.receipt().orElseThrow().equals(receipt));
          } else {
            require(
                tx.execute(
                        "update gs_command_batch set health_receipt=? where batch_id=?::uuid",
                        receipt.toByteArray(),
                        plan.getBatchId())
                    == 1);
          }
          return true;
        });
  }

  private static Binding bind(DSLContext tx, RegionOwner writer, String id) {
    var region = lockForWork(tx, writer);
    require(id.equals(text(region, "open_batch_id")));
    var row = tx.fetchSingle("select * from gs_command_batch where batch_id=?::uuid", id);
    var proof = parse(row);
    require(
        proof.plan().getBatchId().equals(id)
            && HealthBatchContract.writerFor(proof.plan(), writer));
    return proof;
  }

  static boolean ready(Record row) {
    return row.get("health_plan") == null || parse(row).receipt().isPresent();
  }

  private static Binding parse(Record row) {
    try {
      byte[] original = row.get("health_plan", byte[].class);
      require(original != null);
      var plan = SealedHealthPlan.parseFrom(original);
      var originalTurn =
          CommandTurn.newBuilder()
              .setOwner(CommandSql.owner(row))
              .setTickId(CommandSql.number(row, "tick_id"))
              .build();
      require(
          HealthBatchContract.valid(plan)
              && plan.getTurn().equals(originalTurn)
              && plan.getBatchId().equals(text(row, "batch_id"))
              && Arrays.equals(original, plan.toByteArray()));
      byte[] allocated = row.get("health_allocation", byte[].class);
      var allocation =
          allocated == null
              ? Optional.<HealthAllocation>empty()
              : Optional.of(HealthAllocation.parseFrom(allocated));
      require(allocation.isEmpty() || HealthBatchContract.matches(plan, allocation.orElseThrow()));
      byte[] finished = row.get("health_receipt", byte[].class);
      var receipt =
          finished == null
              ? Optional.<HealthReceipt>empty()
              : Optional.of(HealthReceipt.parseFrom(finished));
      require(
          receipt.isEmpty()
              || allocation
                  .filter(a -> HealthBatchContract.matches(plan, a, receipt.orElseThrow()))
                  .isPresent());
      return new Binding(plan, allocation, receipt);
    } catch (InvalidProtocolBufferException invalid) {
      throw new IllegalStateException("Unreadable sealed health evidence", invalid);
    }
  }
}
