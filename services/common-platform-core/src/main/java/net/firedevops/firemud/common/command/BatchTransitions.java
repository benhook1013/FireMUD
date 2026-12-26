package net.firedevops.firemud.common.command;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
        || !current.equals(planned.getTurn())
        || picked.getMovesCount() != planned.getPlansCount()) {
      return Seal.REJECT;
    }
    var commands = new HashSet<String>();
    var actors = new HashSet<String>();
    int retained = 0;
    for (int i = 0; i < picked.getMovesCount(); i++) {
      var move = picked.getMoves(i);
      var plan = planned.getPlans(i);
      if (!MoveBatchContract.validPick(current.getOwner(), move)
          || !move.equals(plan.getMove())
          || !commands.add(move.getCommandId())
          || !actors.add(move.getPlayer().getCharacterId())
          || plan.getCost() <= 0
          || !plan.hasStepDelayMs()
          || plan.getStepDelayMs() < 0
          || !(MoveBatchContract.validRoute(plan.getRoute())
              || !plan.getRefusalReason().isBlank())) {
        return Seal.REJECT;
      }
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
      String id, CommandTurn turn, List<MovePlan> plans, Optional<MoveBatch> world) {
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
    if (sealed.world().isEmpty()) {
      return answers.isEmpty() ? Finish.COMMIT : Finish.REJECT;
    }
    return answers.isPresent()
            && MoveBatchContract.answersMatch(sealed.world().get(), answers.get())
        ? Finish.COMMIT
        : Finish.REJECT;
  }

  /** Reject a different dispatch before it can be sealed, even with a valid digest of its own. */
  private static boolean exactSubset(Sealed sealed) {
    if (sealed.plans().isEmpty() || !MoveBatchContract.uuid(sealed.id())) {
      return false;
    }
    if (sealed.world().isEmpty()) {
      return sealed.plans().stream().allMatch(plan -> !plan.getRefusalReason().isBlank());
    }
    var batch = sealed.world().get();
    if (!sealed.id().equals(batch.getBatchId())
        || !sealed.turn().equals(batch.getTurn())
        || !MoveBatchContract.valid(batch)) {
      return false;
    }
    int member = 0;
    for (int ordinal = 0; ordinal < sealed.plans().size(); ordinal++) {
      var plan = sealed.plans().get(ordinal);
      if (!plan.getRefusalReason().isBlank()) {
        continue;
      }
      if (member >= batch.getMembersCount()) {
        return false;
      }
      var sent = batch.getMembers(member++);
      if (sent.getOrdinal() != ordinal
          || !sent.getMove().equals(plan.getMove())
          || !sent.getRoute().equals(plan.getRoute())) {
        return false;
      }
    }
    return member == batch.getMembersCount();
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
    var next = request.getInstalling();
    if (!MoveBatchContract.validOwner(next)
        || !(request.hasOpenBatch() || request.hasNothingForWorld())) {
      return Settle.CONFLICT;
    }
    if (installed.isPresent()) {
      var prior = installed.get().getInstalling();
      if (!next.getRegion().equals(prior.getRegion())) {
        return Settle.CONFLICT;
      }
      if (next.getOwnerCount() < prior.getOwnerCount()) {
        return Settle.STALE;
      }
      if (next.getOwnerCount() == prior.getOwnerCount()) {
        // Trace request IDs may change on retry. The stored batch ID and digest
        // bind every semantic field of the original World subset.
        var previous = installed.get();
        if (!prior.equals(next)
            || previous.hasOpenBatch() != request.hasOpenBatch()
            || !previous.getOpenBatch().getBatchId().equals(request.getOpenBatch().getBatchId())
            || !previous.getOpenBatch().getDigest().equals(request.getOpenBatch().getDigest())) {
          return Settle.CONFLICT;
        }
        if (request.hasOpenBatch()
            && (request.getOpenBatch().getTurn().getOwner().getRegionEpoch()
                    != next.getRegionEpoch()
                || stored.isEmpty()
                || !MoveBatchContract.answersMatch(request.getOpenBatch(), stored.get()))) {
          return Settle.CONFLICT;
        }
        return Settle.REPLAY;
      }
      if (next.getRegionEpoch() < prior.getRegionEpoch()
          || (next.getRegionEpoch() != prior.getRegionEpoch() && request.hasOpenBatch())
          || next.getExecutorFence().equals(prior.getExecutorFence())) {
        return Settle.CONFLICT;
      }
    }
    if (request.hasNothingForWorld()) {
      return Settle.INSTALL_EMPTY;
    }
    var batch = request.getOpenBatch();
    var old = batch.getTurn().getOwner();
    if (!MoveBatchContract.valid(batch)
        || !old.getRegion().equals(next.getRegion())
        || old.getOwnerCount() >= next.getOwnerCount()
        || old.getRegionEpoch() != next.getRegionEpoch()
        || old.getExecutorFence().equals(next.getExecutorFence())) {
      return Settle.CONFLICT;
    }
    if (stored.isPresent()) {
      return MoveBatchContract.answersMatch(batch, stored.get())
          ? Settle.KEEP_ANSWERS
          : Settle.CONFLICT;
    }
    return Settle.RECORD_NEVER;
  }
}
