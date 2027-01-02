package net.firedevops.firemud.common.command;

import static net.firedevops.firemud.common.command.MoveBatchContract.uuid;
import static net.firedevops.firemud.common.command.MoveBatchContract.validOwner;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.util.Comparator;
import java.util.HashSet;
import net.firedevops.firemud.entitymanagement.v1.HealthActor;
import net.firedevops.firemud.entitymanagement.v1.HealthAllocation;
import net.firedevops.firemud.entitymanagement.v1.HealthContribution;
import net.firedevops.firemud.entitymanagement.v1.HealthReceipt;
import net.firedevops.firemud.entitymanagement.v1.SealedHealthPlan;
import net.firedevops.firemud.gamesession.v1.RegionOwner;

/** Exact bindings for an original regional tick, Entity allocations and their answers. */
public final class HealthBatchContract {
  private static final int MAX_CONTRIBUTIONS = 128;
  private static final Comparator<HealthActor> ACTOR_ORDER =
      Comparator.comparing(HealthActor::getNamespaceId).thenComparing(HealthActor::getActorId);
  private static final Comparator<HealthContribution> CONTRIBUTION_ORDER =
      Comparator.comparing(HealthBatchContract::source)
          .thenComparingInt(HealthContribution::getSlot);

  private HealthBatchContract() {}

  public static boolean valid(SealedHealthPlan plan) {
    var turn = plan.getTurn();
    if (!known(plan)
        || plan.getSchema() != 1
        || !known(turn)
        || !validOwner(turn.getOwner())
        || !turn.hasTickId()
        || turn.getTickId() < 0
        || !uuid(plan.getBatchId())
        || plan.getTargetsCount() == 0
        || plan.getTargetsCount() > MAX_CONTRIBUTIONS) {
      return false;
    }
    var slots = new HashSet<Slot>();
    HealthActor previousActor = null;
    for (var target : plan.getTargetsList()) {
      var actor = target.getActor();
      if (!known(target)
          || !known(actor)
          || !uuid(actor.getNamespaceId())
          || !uuid(actor.getActorId())
          || (previousActor != null && ACTOR_ORDER.compare(previousActor, actor) >= 0)
          || !target.hasExpectedRevision()
          || target.getExpectedRevision() < 0
          || target.getExpectedRevision() == Long.MAX_VALUE
          || target.getContributionsCount() == 0
          || target.getContributionsCount() > MAX_CONTRIBUTIONS) {
        return false;
      }
      HealthContribution previous = null;
      for (var contribution : target.getContributionsList()) {
        var source = source(contribution);
        if (!known(contribution)
            || !CommandIntake.isV7(source)
            || !contribution.hasSlot()
            || contribution.getSlot() < 0
            || (previous != null && CONTRIBUTION_ORDER.compare(previous, contribution) >= 0)
            || !slots.add(new Slot(source, contribution.getSlot()))
            || slots.size() > MAX_CONTRIBUTIONS) {
          return false;
        }
        previous = contribution;
      }
      previousActor = actor;
    }
    return true;
  }

  private record Slot(String source, int ordinal) {}

  private static String source(HealthContribution contribution) {
    return switch (contribution.getSourceCase()) {
      case COMMAND_ROOT_EFFECT_ID -> contribution.getCommandRootEffectId();
      case ADMITTED_ACTION_ID -> contribution.getAdmittedActionId();
      case SOURCE_NOT_SET -> "";
    };
  }

  private static boolean known(Message value) {
    return value.getUnknownFields().asMap().isEmpty();
  }

  public static boolean writerFor(SealedHealthPlan plan, RegionOwner writer) {
    var original = plan.getTurn().getOwner();
    return validOwner(writer)
        && writer.getRegion().equals(original.getRegion())
        && writer.getRegionEpoch() == original.getRegionEpoch()
        && (writer.equals(original) || writer.getOwnerCount() > original.getOwnerCount());
  }

  public static ByteString digest(SealedHealthPlan plan) {
    return CommandIntake.fingerprint(plan.toByteString());
  }

  public static boolean matches(SealedHealthPlan plan, HealthAllocation allocation) {
    return known(allocation)
        && allocation.getPlanDigest().equals(digest(plan))
        && allocation.getEffectIdsCount() == plan.getTargetsCount()
        && allocation.getEffectIdsList().stream().allMatch(CommandIntake::isV7)
        && new HashSet<>(allocation.getEffectIdsList()).size() == plan.getTargetsCount();
  }

  public static boolean matches(
      SealedHealthPlan plan, HealthAllocation allocation, HealthReceipt receipt) {
    if (!known(receipt)
        || !matches(plan, allocation)
        || !receipt.getAllocation().equals(allocation)
        || receipt.getAnswersCount() != plan.getTargetsCount()) {
      return false;
    }
    for (int i = 0; i < receipt.getAnswersCount(); i++) {
      var answer = receipt.getAnswers(i);
      var target = plan.getTargets(i);
      var value = answer.getValue();
      if (!known(answer)
          || !known(value)
          || !answer.getActor().equals(target.getActor())
          || !answer.getEffectId().equals(allocation.getEffectIds(i))
          || value.getRevision() != target.getExpectedRevision() + 1
          || value.getMaximum() < 1
          || value.getCurrent() < 0
          || value.getCurrent() > value.getMaximum()) {
        return false;
      }
    }
    return true;
  }
}
