package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.firedevops.firemud.common.authoring.WorldContent.Topic;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner.VerifiedAdmission;
import org.jspecify.annotations.Nullable;

/**
 * Hands the commands of one freshly verified ordinary admission to their canonical owners. MOVE is
 * only retained here, with the exact admission that may run it; the region's own executor selects,
 * plans and commits it. No default registration exists.
 */
public final class OrdinaryGameplayCommandOwner {
  private static final Duration POLL = Duration.ofMillis(50);
  private static final long LOOK_SECONDS = 5L;

  /** Reads the admitted actor's current room from its World, Entity and Game Logic owners. */
  @FunctionalInterface
  public interface Look {
    PlayerOutput look(VerifiedAdmission admission, Deadline deadline);
  }

  /** Reads the HELP topics published with the version this target runs, by key. */
  @FunctionalInterface
  public interface HelpTopics {
    Map<String, Topic> read(CanonicalPlayableTarget target);
  }

  public enum MoveOutcome {
    APPLIED,
    NOT_APPLIED,
    /** Retained and still to be settled by the region executor; it is never sent again. */
    PENDING,
    /** Nothing was retained: an earlier MOVE of this admission is still unsettled. */
    EARLIER_MOVE_PENDING,
    /** Nothing was retained: no executor of this region is running here. */
    REGION_UNAVAILABLE
  }

  private static final int STATEMENT_SECONDS = 2;
  private final GameplayCommandRepository commands;
  private final Predicate<UUID> regionServing;
  private final @Nullable Look look;
  private final HelpTopics helpTopics;
  private final Duration moveWait;
  private final Clock clock;

  /**
   * @param regionServing whether this process runs the canonical executor of that region, usually
   *     {@link OrdinaryFirstWalkRegionExecutor#running}
   * @param look null while no ordinary LOOK owner is composed
   */
  OrdinaryGameplayCommandOwner(
      GameplayCommandRepository commands,
      Predicate<UUID> regionServing,
      @Nullable Look look,
      HelpTopics helpTopics,
      Duration moveWait,
      Clock clock) {
    // A connection runs one command at a time, so a stalled database must not hold it for long.
    this.commands = commands.withStatementTimeout(STATEMENT_SECONDS);
    this.regionServing = Objects.requireNonNull(regionServing);
    this.look = look;
    this.helpTopics = Objects.requireNonNull(helpTopics);
    this.moveWait = Objects.requireNonNull(moveWait);
    this.clock = Objects.requireNonNull(clock);
    if (moveWait.isNegative()) throw new IllegalArgumentException("A MOVE wait is required");
  }

  /** Empty only while no LOOK owner exists. A failed or unanswered read is thrown. */
  public Optional<PlayerOutput> look(VerifiedAdmission admission) {
    Objects.requireNonNull(admission);
    return look == null
        ? Optional.empty()
        : Optional.of(look.look(admission, Deadline.after(LOOK_SECONDS, TimeUnit.SECONDS)));
  }

  /** A failed or unanswered read is thrown. */
  public Map<String, Topic> helpTopics(CanonicalPlayableTarget target) {
    return helpTopics.read(Objects.requireNonNull(target));
  }

  /**
   * Retains one MOVE and waits a bounded time for its durable outcome. The database refuses the row
   * unless this exact admission is still the active one. Callers serialize one connection's
   * commands, so an admission never has two unsettled moves. Once the MOVE is retained, a failed
   * read of its outcome answers {@link MoveOutcome#PENDING}: the executor may still apply it.
   */
  public MoveOutcome move(
      VerifiedAdmission admission,
      CanonicalPlayableTarget target,
      TextCommand move,
      BooleanSupplier waiting) {
    if (move.type() != TextCommandType.MOVE || move.args().size() != 1) {
      throw new IllegalArgumentException("One parsed MOVE direction is required");
    }
    if (!regionServing.test(admission.regionId())) return MoveOutcome.REGION_UNAVAILABLE;
    if (commands.hasUnsettledCanonicalMove(admission.originalTransitionId())) {
      return MoveOutcome.EARLIER_MOVE_PENDING;
    }
    GameplayCommand retained;
    try {
      retained = commands.save(command(admission, target, move));
    } catch (RuntimeException unanswered) {
      // None was unsettled before this call, so an unsettled MOVE now is this one.
      if (commands.hasUnsettledCanonicalMove(admission.originalTransitionId())) {
        return MoveOutcome.PENDING;
      }
      throw unanswered;
    }
    long started = System.nanoTime();
    while (true) {
      var outcome = outcome(retained.getId(), admission);
      if (outcome != MoveOutcome.PENDING
          || System.nanoTime() - started >= moveWait.toNanos()
          || !waiting.getAsBoolean()) return outcome;
      try {
        Thread.sleep(POLL);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return MoveOutcome.PENDING;
      }
    }
  }

  private MoveOutcome outcome(long rowId, VerifiedAdmission admission) {
    Optional<GameplayCommand> found;
    try {
      found =
          commands.findCanonicalMove(
              rowId, admission.originalTransitionId(), admission.finalSessionSha256());
    } catch (RuntimeException unanswered) {
      return MoveOutcome.PENDING;
    }
    var current =
        found.orElseThrow(() -> new IllegalStateException("Retained MOVE is unavailable"));
    if (current.getCompletedAt() == null) return MoveOutcome.PENDING;
    return "APPLIED".equals(current.getExecutionOutcome())
        ? MoveOutcome.APPLIED
        : MoveOutcome.NOT_APPLIED;
  }

  private GameplayCommand command(
      VerifiedAdmission admission, CanonicalPlayableTarget target, TextCommand move) {
    var command = new GameplayCommand();
    command.setCommandId("move-" + UUID.randomUUID());
    command.setCommandName("MOVE");
    command.setCommandText(move.rawLine());
    command.setSanitizedCommandText(move.rawLine());
    command.setTenantId(target.gameSessionTenantId());
    command.setGameInstanceId(target.gameInstanceId());
    // The canonical session is named by the retained admission below, never by a numeric row.
    command.setSessionId(0L);
    command.setAccountUuid(admission.accountId());
    command.setRegionId(admission.regionId().toString());
    command.setRegionEpoch(admission.regionEpoch());
    command.setPlayableStateScope(admission.playableStateScope());
    command.setWorldSlug(target.worldSlug());
    command.setRealmSlug(target.realmSlug());
    command.setPointerVersion(target.pointerVersion());
    command.setExecutionOutcome("ACCEPTED");
    command.setGameplayResult("PENDING");
    command.setAcceptedAt(Instant.ofEpochMilli(clock.millis()));
    command.setOriginalMoveTransitionId(admission.originalTransitionId());
    command.setOriginalMoveFinalSessionSha256(admission.finalSessionSha256());
    return command;
  }
}
