package net.firedevops.firemud.common.command;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.SettleItemRegionRequest;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;

/** Allowed transitions for the rows read under each owner's region lock. No I/O or scheduling. */
public final class BatchTransitions {
  private BatchTransitions() {}

  public enum Seal {
    REJECT,
    RECHECK_ELIGIBILITY,
    SEAL
  }

  /** Waiting contains the current versions of the picked rows still waiting at seal. */
  public static Seal seal(
      PlanMovesRequest picked,
      PlanMovesResponse planned,
      CommandTurn current,
      boolean openBatch,
      Map<String, PickedMove> waiting,
      Optional<Sealed> candidate) {
    var proposed = candidate.map(Sealed::plans).orElse(List.of());
    if (!MoveBatchContract.validOwner(current.getOwner())
        || !current.hasTickId()
        || current.getTickId() < 0
        || openBatch
        || !current.equals(picked.getTurn())
        || !MovePlanChecks.matches(picked, planned)
        || (!picked.getMovesList().isEmpty() && !MovePlanChecks.valid(picked))) {
      return Seal.REJECT;
    }
    int retained = 0;
    for (int i = 0; i < picked.getMovesCount(); i++) {
      var move = picked.getMoves(i);
      var plan = planned.getPlans(i);
      if (move.equals(waiting.get(move.getCommandId()))) {
        if (retained >= proposed.size() || !plan.equals(proposed.get(retained++))) {
          return Seal.REJECT;
        }
      }
    }
    if (retained != proposed.size()) {
      return Seal.REJECT;
    }
    if (candidate.isEmpty()) {
      return Seal.RECHECK_ELIGIBILITY;
    }
    var batch = candidate.get();
    return current.equals(batch.turn()) && exactSubset(batch) ? Seal.SEAL : Seal.REJECT;
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable values.")
  public record Sealed(
      String id,
      CommandTurn turn,
      List<MovePlan> plans,
      Optional<MoveBatch> world,
      Optional<ItemBatch> entity) {
    public Sealed(String id, CommandTurn turn, List<MovePlan> plans, Optional<MoveBatch> world) {
      this(id, turn, plans, world, Optional.empty());
    }

    public Sealed {
      plans = List.copyOf(plans);
    }
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable values.")
  public record Progress(RegionOwner owner, long lastTick, Optional<String> openId) {}

  public enum Finish {
    COMMIT,
    RETURN_STORED,
    REJECT
  }

  /** Terminal rows read by tenant, instance, region, epoch, tick and batch, in ordinal order. */
  public record FinishedMember(int ordinal, String commandId) {}

  /** A last-finished ID alone cannot supply missing results. */
  public static boolean completeHistory(Sealed batch, List<FinishedMember> results) {
    if (results.isEmpty() || results.size() != batch.plans().size()) {
      return false;
    }
    for (int i = 0; i < results.size(); i++) {
      var row = results.get(i);
      if (row.ordinal() != i
          || !row.commandId().equals(batch.plans().get(i).getMove().getCommandId())) {
        return false;
      }
    }
    return true;
  }

  /** alreadyFinished requires completeHistory for this batch. A replay writes nothing. */
  public static Finish finish(
      Progress current,
      RegionOwner writer,
      Sealed sealed,
      boolean alreadyFinished,
      Optional<MoveBatchAnswers> answers) {
    return finish(current, writer, sealed, alreadyFinished, answers, Optional.empty());
  }

  public static Finish finish(
      Progress current,
      RegionOwner writer,
      Sealed sealed,
      boolean alreadyFinished,
      Optional<MoveBatchAnswers> answers,
      Optional<ItemBatchAnswers> items) {
    if (alreadyFinished) {
      return Finish.RETURN_STORED;
    }
    var original = sealed.turn();
    var installed = current.owner();
    if (current.openId().filter(sealed.id()::equals).isEmpty()
        || !original.hasTickId()
        || original.getTickId() < 0
        || current.lastTick() != original.getTickId() - 1
        || !MoveBatchContract.validOwner(installed)
        || !writer.equals(installed)
        || !original.getOwner().getRegion().equals(installed.getRegion())
        || original.getOwner().getRegionEpoch() != installed.getRegionEpoch()
        || original.getOwner().getOwnerCount() > installed.getOwnerCount()
        || (original.getOwner().getOwnerCount() == installed.getOwnerCount()
            && !original.getOwner().equals(installed))
        || !exactSubset(sealed)) {
      return Finish.REJECT;
    }
    if (sealed.world().isPresent() != answers.isPresent()
        || sealed.entity().isPresent() != items.isPresent()
        || (answers.isPresent()
            && !MoveBatchContract.answersMatch(sealed.world().orElseThrow(), answers.get()))
        || (items.isPresent()
            && !ItemBatchContract.answersMatch(sealed.entity().orElseThrow(), items.get()))) {
      return Finish.REJECT;
    }
    return Finish.COMMIT;
  }

  /** Reject a different dispatch before seal, even with a valid digest of its own. */
  private static boolean exactSubset(Sealed sealed) {
    if (sealed.plans().isEmpty() || !MoveBatchContract.uuid(sealed.id())) {
      return false;
    }
    var world = sealed.world().orElse(MoveBatch.getDefaultInstance());
    var entity = sealed.entity().orElse(ItemBatch.getDefaultInstance());
    if ((sealed.world().isPresent()
            && (!sealed.id().equals(world.getBatchId())
                || !sealed.turn().equals(world.getTurn())
                || !MoveBatchContract.valid(world)))
        || (sealed.entity().isPresent()
            && (!sealed.id().equals(entity.getBatchId())
                || !sealed.turn().equals(entity.getTurn())
                || !ItemBatchContract.valid(entity)))) {
      return false;
    }
    int steps = 0;
    int items = 0;
    var effects = new HashSet<String>();
    for (int ordinal = 0; ordinal < sealed.plans().size(); ordinal++) {
      var plan = sealed.plans().get(ordinal);
      if (!MovePlanChecks.validPlan(plan)) {
        return false;
      }
      if (plan.hasRoute()) {
        if (steps >= world.getMembersCount()) {
          return false;
        }
        var sent = world.getMembers(steps++);
        if (sent.getOrdinal() != ordinal
            || !sent.getMove().equals(plan.getMove())
            || !sent.getRoute().equals(plan.getRoute())
            || !effects.add(sent.getEffectId())) {
          return false;
        }
      } else if (plan.hasItem()) {
        if (items >= entity.getMembersCount()) {
          return false;
        }
        var sent = entity.getMembers(items++);
        if (sent.getOrdinal() != ordinal
            || !sent.getMove().equals(plan.getMove())
            || !sent.getMutation().equals(plan.getItem())
            || !effects.add(sent.getEffectId())) {
          return false;
        }
      }
    }
    return steps == world.getMembersCount() && items == entity.getMembersCount();
  }

  /** The two answer sets of one locked World region. Only successful operations change them. */
  public record WorldAnswers(
      Optional<MoveBatchAnswers> latest, Optional<MoveBatchAnswers> settled) {
    public Optional<MoveBatchAnswers> find(String batchId) {
      return latest
          .filter(a -> batchId.equals(a.getBatchId()))
          .or(() -> settled.filter(a -> batchId.equals(a.getBatchId())));
    }

    public WorldAnswers afterApply(MoveBatchAnswers answers) {
      return new WorldAnswers(Optional.of(answers), settled);
    }

    public WorldAnswers afterInstallation(Optional<MoveBatchAnswers> answers) {
      return new WorldAnswers(answers.or(() -> latest), answers);
    }
  }

  /** The two answer sets of one locked Entity region. Only successful operations change them. */
  public record EntityAnswers(
      Optional<ItemBatchAnswers> latest, Optional<ItemBatchAnswers> settled) {
    public Optional<ItemBatchAnswers> find(String batchId) {
      return latest
          .filter(a -> batchId.equals(a.getBatchId()))
          .or(() -> settled.filter(a -> batchId.equals(a.getBatchId())));
    }

    public EntityAnswers afterApply(ItemBatchAnswers answers) {
      return new EntityAnswers(Optional.of(answers), settled);
    }

    public EntityAnswers afterInstallation(Optional<ItemBatchAnswers> answers) {
      return new EntityAnswers(answers.or(() -> latest), answers);
    }
  }

  public enum Apply {
    RETURN_STORED,
    CHECK_AND_APPLY,
    NOT_OWNER,
    STALE_TICK,
    CONFLICT
  }

  public static Apply apply(
      Optional<RegionOwner> installed,
      long lastBatchTick,
      MoveBatch batch,
      Optional<MoveBatchAnswers> stored) {
    if (!MoveBatchContract.valid(batch)) {
      return Apply.CONFLICT;
    }
    if (stored.isPresent()) {
      return MoveBatchContract.answersMatch(batch, stored.get())
          ? Apply.RETURN_STORED
          : Apply.CONFLICT;
    }
    if (installed.isEmpty() || !installed.get().equals(batch.getTurn().getOwner())) {
      return Apply.NOT_OWNER;
    }
    return batch.getTurn().getTickId() > lastBatchTick ? Apply.CHECK_AND_APPLY : Apply.STALE_TICK;
  }

  public static Apply apply(
      Optional<RegionOwner> installed,
      long lastBatchTick,
      ItemBatch batch,
      Optional<ItemBatchAnswers> stored) {
    if (!ItemBatchContract.valid(batch)) {
      return Apply.CONFLICT;
    }
    if (stored.isPresent()) {
      return ItemBatchContract.answersMatch(batch, stored.get())
          ? Apply.RETURN_STORED
          : Apply.CONFLICT;
    }
    if (installed.isEmpty() || !installed.get().equals(batch.getTurn().getOwner())) {
      return Apply.NOT_OWNER;
    }
    return batch.getTurn().getTickId() > lastBatchTick ? Apply.CHECK_AND_APPLY : Apply.STALE_TICK;
  }

  public enum Settle {
    INSTALL_EMPTY,
    KEEP_ANSWERS,
    RECORD_NEVER,
    REPLAY,
    STALE,
    CONFLICT
  }

  /** On a successful installation reset the watermark before recording any new answers. */
  public static long installedLastTick(
      Optional<RegionOwner> prior, RegionOwner next, long lastTick) {
    return prior.filter(owner -> owner.getRegionEpoch() == next.getRegionEpoch()).isPresent()
        ? lastTick
        : -1;
  }

  /** World keeps the last installed request. Counts may skip owners that never reached World. */
  public static Settle settle(
      Optional<SettleRegionRequest> installed,
      SettleRegionRequest request,
      Optional<MoveBatchAnswers> stored) {
    var batch = request.getOpenBatch();
    return settle(
        installed.map(r ->
            new Installation(
                r.getInstalling(),
                r.hasOpenBatch(),
                r.getOpenBatch().getBatchId(),
                r.getOpenBatch().getDigest())),
        request.getInstalling(),
        request.hasNothingForWorld(),
        request.hasOpenBatch(),
        batch.getBatchId(),
        batch.getDigest(),
        batch.getTurn().getOwner(),
        request.hasOpenBatch() && MoveBatchContract.valid(batch),
        stored.isPresent(),
        stored.filter(a -> MoveBatchContract.answersMatch(batch, a)).isPresent());
  }

  public static Settle settle(
      Optional<SettleItemRegionRequest> installed,
      SettleItemRegionRequest request,
      Optional<ItemBatchAnswers> stored) {
    var batch = request.getOpenBatch();
    return settle(
        installed.map(r ->
            new Installation(
                r.getInstalling(),
                r.hasOpenBatch(),
                r.getOpenBatch().getBatchId(),
                r.getOpenBatch().getDigest())),
        request.getInstalling(),
        request.hasNothingForEntity(),
        request.hasOpenBatch(),
        batch.getBatchId(),
        batch.getDigest(),
        batch.getTurn().getOwner(),
        request.hasOpenBatch() && ItemBatchContract.valid(batch),
        stored.isPresent(),
        stored.filter(a -> ItemBatchContract.answersMatch(batch, a)).isPresent());
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "Generated protobuf messages are immutable.")
  private record Installation(RegionOwner owner, boolean open, String id, String digest) {}

  private static Settle settle(
      Optional<Installation> installed,
      RegionOwner next,
      boolean empty,
      boolean open,
      String id,
      String digest,
      RegionOwner old,
      boolean valid,
      boolean found,
      boolean matches) {
    if (!MoveBatchContract.validOwner(next) || !(open || empty)) {
      return Settle.CONFLICT;
    }
    if (installed.isPresent()) {
      var previous = installed.get();
      var prior = previous.owner();
      if (!next.getRegion().equals(prior.getRegion())) {
        return Settle.CONFLICT;
      }
      if (next.getOwnerCount() < prior.getOwnerCount()) {
        return Settle.STALE;
      }
      if (next.getOwnerCount() == prior.getOwnerCount()) {
        if (!prior.equals(next)
            || previous.open() != open
            || !previous.id().equals(id)
            || !previous.digest().equals(digest)
            || (open && (old.getRegionEpoch() != next.getRegionEpoch() || !matches))) {
          return Settle.CONFLICT;
        }
        return Settle.REPLAY;
      }
      if (next.getRegionEpoch() < prior.getRegionEpoch()
          || (next.getRegionEpoch() != prior.getRegionEpoch() && open)
          || next.getExecutorFence().equals(prior.getExecutorFence())) {
        return Settle.CONFLICT;
      }
    }
    if (empty) {
      return Settle.INSTALL_EMPTY;
    }
    if (!valid
        || !old.getRegion().equals(next.getRegion())
        || old.getOwnerCount() >= next.getOwnerCount()
        || old.getRegionEpoch() != next.getRegionEpoch()
        || old.getExecutorFence().equals(next.getExecutorFence())) {
      return Settle.CONFLICT;
    }
    if (found) {
      return matches ? Settle.KEEP_ANSWERS : Settle.CONFLICT;
    }
    return Settle.RECORD_NEVER;
  }
}
