package net.firedevops.firemud.common.command;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandNoticeEntry;
import net.firedevops.firemud.gamesession.v1.LookFloor;
import net.firedevops.firemud.gamesession.v1.LookProof;
import net.firedevops.firemud.gamesession.v1.LookWorkSpan;
import net.firedevops.firemud.gamesession.v1.RegionOwner;

/** Pure predicates on already scoped records. Callers own locks, authority and persistence. */
public final class CommandTransitions {
  private CommandTransitions() {}

  public enum State {
    WAITING,
    IN_BATCH,
    APPLIED,
    REFUSED,
    NEVER,
    NOT_APPLIED,
    LOST_BEFORE_STAGING;

    public boolean permits(State next) {
      return switch (this) {
        case WAITING -> next == IN_BATCH || next == NOT_APPLIED;
        case IN_BATCH -> next == APPLIED || next == REFUSED || next == NEVER;
        default -> false;
      };
    }
  }

  /** NOT_SERVED is a local lookup miss. It cannot appear in an end notification. */
  public enum EndReason {
    ENDED_BY_ACCOUNT,
    UNCONFIRMED,
    CONTINUITY_OVER,
    LOGOUT,
    DISCONNECTED
  }

  public enum HolderEvidence {
    SERVED,
    NOT_SERVED,
    NO_REPLY,
    GONE,
    CRASHED,
    REPLACED
  }

  public enum Disposition {
    KEEP,
    ASK_HOLDER,
    WAIT,
    DROP,
    CANCEL_GENERATION
  }

  private static final Duration HOLDER_TIMEOUT = Duration.ofSeconds(50);

  /** Elapsed time is local to the new owner, from its first query to this holder. */
  public static Disposition waitingAfterHandoff(
      CommandHolder asked,
      Optional<CommandHolder> governing,
      HolderEvidence evidence,
      Duration elapsed) {
    if (governing.isEmpty()) {
      return Disposition.WAIT;
    }
    if (!asked.equals(governing.get())) {
      return Disposition.ASK_HOLDER;
    }
    return switch (evidence) {
      case NOT_SERVED -> Disposition.ASK_HOLDER;
      case NO_REPLY -> elapsed.compareTo(HOLDER_TIMEOUT) >= 0 ? Disposition.DROP : Disposition.WAIT;
      case GONE -> Disposition.DROP;
      case SERVED, REPLACED -> Disposition.KEEP;
      case CRASHED -> Disposition.CANCEL_GENERATION;
    };
  }

  /** Scope a proven restart to the original holder. Callers still verify the locked command. */
  public static boolean cancelledByRestart(
      State state, long savedGeneration, long lostGeneration, boolean transferred) {
    return state == State.WAITING && savedGeneration == lostGeneration && !transferred;
  }

  public enum NoticeRecipient {
    CONNECTION,
    SERVICE;

    public boolean accepts(CommandNoticeEntry entry) {
      if (entry.hasHolder() != (this == CONNECTION)) {
        return false;
      }
      if (entry.hasCommandId()) {
        return CommandIntake.isV7(entry.getCommandId());
      }
      return this == CONNECTION
          && entry.hasBrokenPath()
          && entry.getBrokenPath() > 0
          && entry.getState().isEmpty()
          && entry.getReason().isEmpty()
          && !entry.hasResultVersion()
          && !entry.hasRoomInstanceId();
    }

    public boolean canDelete(boolean confirmed, boolean allRemainingHoldersGoneOrSuperseded) {
      return confirmed || (this == CONNECTION && allRemainingHoldersGoneOrSuperseded);
    }
  }

  /** After verifying the scope and server, process breaks independently of answer deduplication. */
  public static long pathAfterNotice(CommandNoticeEntry entry, CommandHolder current, long path) {
    return entry.hasBrokenPath()
            && NoticeRecipient.CONNECTION.accepts(entry)
            && entry.getHolder().equals(current)
        ? resumedPath(path, entry.getBrokenPath())
        : path;
  }

  public static boolean shouldAnswer(
      CommandNoticeEntry entry, CommandHolder current, boolean alreadyAnswered) {
    return !alreadyAnswered
        && entry.hasCommandId()
        && NoticeRecipient.CONNECTION.accepts(entry)
        && entry.getHolder().equals(current);
  }

  public static long recordBreak(long stored, long failedPath) {
    return Math.max(stored, failedPath);
  }

  public static long resumedPath(long lastPath, long brokenPath) {
    return lastPath > brokenPath ? lastPath : Math.incrementExact(brokenPath);
  }

  public static boolean installsSuccessor(RegionOwner prior, RegionOwner next, boolean openBatch) {
    return MoveBatchContract.validOwner(prior)
        && MoveBatchContract.validOwner(next)
        && prior.getRegion().equals(next.getRegion())
        && next.getRegionEpoch() >= prior.getRegionEpoch()
        && (!openBatch || next.getRegionEpoch() == prior.getRegionEpoch())
        && !next.getExecutorFence().isBlank()
        && !prior.getExecutorFence().equals(next.getExecutorFence())
        && prior.getOwnerCount() > 0
        && prior.getOwnerCount() < Long.MAX_VALUE
        && next.getOwnerCount() == prior.getOwnerCount() + 1;
  }

  /** Apply only after validating the successor and finishing any open batch. */
  public record ActorPace(long lastServedTick, Optional<Long> lastStepTick) {
    public ActorPace forEpoch(long previous, long next) {
      return previous == next ? this : new ActorPace(-1, Optional.empty());
    }
  }

  /** The caller must reconcile the old epoch and prove this player command was never claimed. */
  public static State onEpochChange(State current, boolean provenUnclaimedPlayer) {
    return switch (current) {
      case IN_BATCH ->
          throw new IllegalStateException("Finish the open batch before changing epoch");
      case WAITING -> {
        if (!provenUnclaimedPlayer)
          throw new IllegalStateException("Unresolved command blocks epoch change");
        yield State.NOT_APPLIED;
      }
      default -> current;
    };
  }

  /** The immediate next tick is the only legal idle advance. Test after acquiring the lock. */
  public static boolean canAdvanceIdle(
      RegionOwner installed,
      RegionOwner expected,
      long lastTick,
      long tick,
      boolean active,
      boolean leaseCurrent,
      boolean openBatch,
      boolean eligibleWork) {
    return installed.equals(expected)
        && active
        && leaseCurrent
        && !openBatch
        && !eligibleWork
        && tick >= 0
        && tick == lastTick + 1;
  }

  public static long firstStepTick(
      long nextTick, Optional<Long> lastStep, long delayMs, int tickMs) {
    if (nextTick < 0 || delayMs < 0 || tickMs <= 0) {
      throw new IllegalArgumentException("Invalid step timing");
    }
    return lastStep
        .map(tick -> Math.max(nextTick, Math.addExact(tick, Math.ceilDiv(delayMs, tickMs))))
        .orElse(nextTick);
  }

  /** Only preceding steps from this connection enter the LOOK barrier. */
  public enum Step {
    UNSAVED,
    WAITING,
    SEALED,
    FINISHED;

    public boolean holdsLook(long firstTick, long nextTick) {
      return this == UNSAVED || this == SEALED || (this == WAITING && firstTick <= nextTick);
    }
  }

  public record PrecedingStep(Step state, long firstTick) {}

  public enum LookDecision {
    READ,
    WAIT,
    STEP_UNDER_WAY
  }

  /** Re-evaluate the remaining preceding steps after every save or finish. */
  public static LookDecision look(List<PrecedingStep> steps, long nextTick, boolean expired) {
    if (steps.stream().noneMatch(s -> s.state().holdsLook(s.firstTick(), nextTick))) {
      return LookDecision.READ;
    }
    return expired ? LookDecision.STEP_UNDER_WAY : LookDecision.WAIT;
  }

  public record Queued(State state, long path, boolean dependsOnPlace) {
    public boolean droppedByFailure(long brokenPath) {
      return state == State.WAITING && dependsOnPlace && path <= brokenPath;
    }

    public boolean droppedByStepBack(long newPath, CommandIntake.Admission decision) {
      return decision == CommandIntake.Admission.ACCEPT
          && state == State.WAITING
          && dependsOnPlace
          && path < newPath;
    }
  }

  /** Both pick and the fresh idle check use the head of each independent order. */
  public static boolean eligible(boolean firstInLine, long firstTick, long tick) {
    return firstInLine && firstTick <= tick;
  }

  public static boolean provesFloor(LookFloor floor, LookWorkSpan span, LookProof proof) {
    return floor.hasRegion()
        && floor.getRegionEpoch() > 0
        && floor.getRoomInstanceId() > 0
        && floor.hasCommittedTick()
        && floor.getCommittedTick() >= -1
        && span.hasLastWorkTick()
        && span.getLastWorkTick() >= -1
        && span.getLastWorkTick() <= floor.getCommittedTick()
        && span.hasNoLaterWorkThroughTick()
        && span.getNoLaterWorkThroughTick() == floor.getCommittedTick()
        && floor.equals(proof.getFloor())
        && proof.hasAppliedWorkTick()
        && proof.getAppliedWorkTick() >= span.getLastWorkTick()
        && proof.hasServedThroughTick()
        && proof.getServedThroughTick() >= floor.getCommittedTick()
        && !proof.getComponentVersion().isBlank();
  }
}
