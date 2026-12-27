package net.firedevops.firemud.gamesession.region;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.firedevops.firemud.common.command.BatchTransitions.Sealed;
import net.firedevops.firemud.common.command.CommandTransitions.Disposition;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;

/**
 * Game Session's database boundary. Each call owns one short, lock-bounded transaction and releases
 * its connection before returning. All writes compare the installed epoch, fence and owner count.
 */
public interface RegionCommands {
  /** One eligibility query. Empty moves means idle committed. An omitted turn was busy. */
  Map<CommandTurn, PlanMovesRequest> pickOrAdvance(List<CommandTurn> due, Budget budget);

  /** Persist only the unchanged subset, or return empty to check eligibility again on this tick. */
  Optional<Sealed> seal(PlanMovesRequest picked, PlanMovesResponse planned);

  /** Repeating this exact finish is read-only. Read outcomes from history. */
  List<Outcome> finish(RegionOwner writer, Sealed batch, Optional<MoveBatchAnswers> answers);

  List<Outcome> finishItems(
      RegionOwner writer, Sealed batch, Optional<MoveBatchAnswers> answers, ItemBatchAnswers items);

  /**
   * Separate count and cost reserves. No effect work may borrow the action budget or vice versa.
   */
  record Budget(
      int actionCount, int actionCost, int effectCount, int effectCost, int effectsPerTarget) {
    public Budget {
      if (actionCount < 1
          || actionCost < 1
          || effectCount < 1
          || effectCost < 1
          || effectsPerTarget < 1) {
        throw new IllegalArgumentException("Both lanes require capacity");
      }
    }
  }

  @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Immutable protobuf value")
  record Address(CommandRegion region, String server, CommandHolder holder) {}

  record Outcome(String commandId, State state, String reason, Optional<Long> appliedVersion) {}

  enum RecipientKind {
    CONNECTION,
    SERVICE
  }

  @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Immutable typed presentation.")
  record Observation(long tick, int ordinal, RegionalLine line, List<Address> recipients) {
    public Observation {
      recipients = List.copyOf(recipients);
    }
  }

  /** Ticks can only be compared within one region and epoch. */
  record Source(String region, long epoch, long tick) {
    boolean after(Source earlier) {
      return earlier == null
          || epoch > earlier.epoch
          || (epoch == earlier.epoch && tick > earlier.tick);
    }
  }

  record Notice(
      String id,
      RecipientKind recipientKind,
      String recipient,
      List<Result> results,
      List<Observation> observers,
      Source source) {
    public Notice(String id, RecipientKind recipientKind, String recipient, List<Result> results) {
      this(id, recipientKind, recipient, results, List.of(), null);
    }

    public Notice {
      results = List.copyOf(results);
      observers = List.copyOf(observers);
      for (var line : observers) {
        if (recipientKind != RecipientKind.CONNECTION
            || line.recipients().stream().anyMatch(a -> !recipient.equals(a.server())))
          throw new IllegalArgumentException("Observer belongs to a different server");
      }
      if (recipientKind == null || recipient.isBlank()) {
        throw new IllegalArgumentException("Missing notice recipient or results");
      }
      for (var result : results) {
        if (recipientKind == RecipientKind.CONNECTION
            ? result.address().filter(a -> recipient.equals(a.server())).isEmpty()
            : result.address().isPresent()) {
          throw new IllegalArgumentException("Result does not belong to notice recipient");
        }
      }
    }
  }

  /** A path-only notice has an empty command ID, NOT_APPLIED and reason PATH_BROKEN. */
  record Result(
      Optional<Address> address,
      String commandId,
      State state,
      Optional<Long> brokenPath,
      String reason,
      Optional<Long> appliedVersion,
      Optional<Long> room,
      Optional<RegionalLine> line) {
    public Result(
        Optional<Address> address,
        String commandId,
        State state,
        Optional<Long> brokenPath,
        String reason,
        Optional<Long> appliedVersion,
        Optional<Long> room) {
      this(address, commandId, state, brokenPath, reason, appliedVersion, room, Optional.empty());
    }
  }

  /**
   * Discovery is independent of command arrival. Prior is empty only on first use. Closing means a
   * successor has already shut the prior owner out, so only a new installation can open the region.
   * While a batch is open, its original epoch and interval mask the current assignment.
   */
  @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Immutable protobuf value")
  record Target(
      CommandRegion region,
      long epoch,
      Optional<RegionOwner> prior,
      int intervalMs,
      boolean closing,
      boolean openBatch) {
    public Target(CommandRegion region, long epoch, Optional<RegionOwner> prior, int intervalMs) {
      this(region, epoch, prior, intervalMs, false, false);
    }
  }

  record Installed(long lastTick, Optional<Sealed> open) {}

  /** A positive wait reserves no send. A stalled batch remains unresolved. */
  record Retry(int attempts, long waitMs, boolean stalled) {}

  /** Backed by reserved recovery connections, independent of the normal command pool. */
  interface Recovery {
    /** Assigned, non-paused, non-stalled regions, including interrupted installations. */
    Collection<Target> targets();

    /**
     * CAS the exact prior owner, interval and epoch. Return the still-open batch under that lock.
     */
    Installed install(Target target, RegionOwner installing, String tokenCorrelation);

    /** Publish the empty settlement only under this installed owner. */
    void entityReady(RegionOwner owner);

    /** Reserve an exact participant retry, or quarantine the open batch under the same lock. */
    Retry reserveRetry(RegionOwner owner, String batchId);

    List<Outcome> finish(RegionOwner writer, Sealed batch, Optional<MoveBatchAnswers> answers);

    List<Outcome> finishItems(
        RegionOwner writer,
        Sealed batch,
        Optional<MoveBatchAnswers> answers,
        ItemBatchAnswers items);

    /** Governing generations of waiting player commands only. Hold transfers until resolved. */
    List<Address> waiting(RegionOwner owner);

    /** Recheck all holders under lock. On transfer or any change return false and stay settling. */
    boolean activate(RegionOwner owner, Map<Address, Disposition> decisions);

    /** Exact ACTIVE owner, including this server and the live lease correlation. */
    boolean active(RegionOwner owner, String tokenCorrelation, String ownerServer);

    /**
     * Stall immediately on contradictory evidence or when the sealed batch exhausts its retry
     * limits. Keep the batch open for reconciliation without recording a command failure.
     */
    void stall(RegionOwner owner, String reason);

    /** The only source of addressed replies, including after restart. */
    Collection<Notice> pending(int limit);

    void acknowledgeNotices(List<String> ids);

    /** Drop waiting work only. Queue teardown durably when this generation has no sealed work. */
    void end(Address address, EndReason reason);

    /** Include ends drained by finish and those left over from a previous process. */
    List<Address> drained();

    void acknowledgeTeardown(Address address);
  }
}
