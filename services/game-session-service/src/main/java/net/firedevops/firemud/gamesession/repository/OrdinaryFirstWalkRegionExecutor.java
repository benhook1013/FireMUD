package net.firedevops.firemud.gamesession.repository;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the canonical movement executor for one launched {@code playable-dev} region.
 *
 * <p>It borrows the region lease that login holds and renews nothing. Each turn first asks World
 * whether the registration is still current and Redis whether the lease is still held; a positive
 * "no" from either stops it for good. When either cannot answer, that turn does no work. A move
 * left pending by an earlier process is settled before any new command is taken.
 */
final class OrdinaryFirstWalkRegionExecutor implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(OrdinaryFirstWalkRegionExecutor.class);
  private static final String NAMESPACE = "playable-dev";
  private static final int STATEMENT_SECONDS = 2;
  // A command that keeps failing before anything selected it must not block the whole region.
  private static final int MAX_ATTEMPTS = 3;
  // One movement operation is bounded to five seconds; allow it to finish before interrupting it.
  private static final Duration CLOSE_WAIT = Duration.ofSeconds(10);

  private enum Life {
    NEW,
    RUNNING,
    STOPPED
  }

  private final Installation installation;
  private final CanonicalMovementReceivingOwner receiving;
  private final CanonicalMovementReceiptRecoveryOwner recovery;
  private final CanonicalMovementBatchRepository batches;
  private final GameplayCommandRepository commands;
  private final TextCommandParser parser;
  private final Runnable requireRegistration;
  private final Duration idleWait;
  private final Clock clock;
  private final AtomicReference<Life> life = new AtomicReference<>(Life.NEW);
  private final CountDownLatch closing = new CountDownLatch(1);
  private Thread worker;
  private Installation serving;
  private long failingCommand;
  private int failedAttempts;
  private boolean failing;

  /**
   * @param installation login's installation of this region; its original transition must have
   *     committed before {@link #start}
   * @param receiving the same owner that answers World's movement dispatch callback
   * @param requireRegistration asks World, usually {@code
   *     OrdinaryFirstWalkCurrentness#requireServing} for this region's target. World's own
   *     FAILED_PRECONDITION answer means revoked and stops this executor; any other failure means
   *     unknown
   */
  OrdinaryFirstWalkRegionExecutor(
      String namespace,
      Installation installation,
      CanonicalMovementReceivingOwner receiving,
      CanonicalMovementReceiptRecoveryOwner recovery,
      CanonicalMovementBatchRepository batches,
      GameplayCommandRepository commands,
      TextCommandParser parser,
      Runnable requireRegistration,
      Duration idleWait,
      Clock clock) {
    if (!NAMESPACE.equals(namespace)) {
      throw new IllegalStateException("The first-walk region executor runs only in playable-dev");
    }
    this.installation = Objects.requireNonNull(installation);
    this.receiving = Objects.requireNonNull(receiving);
    this.recovery = Objects.requireNonNull(recovery);
    this.batches = Objects.requireNonNull(batches);
    this.commands = commands.withStatementTimeout(STATEMENT_SECONDS);
    this.parser = Objects.requireNonNull(parser);
    this.requireRegistration = Objects.requireNonNull(requireRegistration);
    this.idleWait = Objects.requireNonNull(idleWait);
    this.clock = Objects.requireNonNull(clock);
    if (idleWait.isNegative() || idleWait.isZero()) {
      throw new IllegalArgumentException("A positive region idle wait is required");
    }
  }

  /** Starts once. Refuses unless the registration and this exact committed lease are current. */
  synchronized void start() {
    if (life.get() != Life.NEW) {
      throw new IllegalStateException("The first-walk region executor was already started");
    }
    requireRegistration.run();
    serving = installation.serving();
    worker =
        Thread.ofVirtual()
            .name("first-walk-region-" + serving.status.regionId())
            .unstarted(this::run);
    life.set(Life.RUNNING);
    worker.start();
  }

  /** False before start and as soon as it stopped for any reason. */
  boolean running() {
    return life.get() == Life.RUNNING;
  }

  /** Finishes the current bounded operation, then stops. A pending move stays for recovery. */
  @Override
  public synchronized void close() {
    closing.countDown();
    if (worker == null) {
      life.set(Life.STOPPED);
      return;
    }
    try {
      if (!worker.join(CLOSE_WAIT)) {
        worker.interrupt();
        worker.join(CLOSE_WAIT);
      }
    } catch (InterruptedException interrupted) {
      worker.interrupt();
      Thread.currentThread().interrupt();
    }
  }

  private void run() {
    try {
      while (closing.getCount() > 0) {
        boolean worked = false;
        try {
          if (registrationRevoked()) {
            LOG.warn("First-walk region executor stopped reason=REGISTRATION_NOT_CURRENT");
            return;
          }
          if (serving.leaseLost()) {
            LOG.warn("First-walk region executor stopped reason=REGION_LEASE_LOST");
            return;
          }
          worked = turn();
          failing = false;
        } catch (RuntimeException unavailable) {
          // Nothing is assumed about the failed operation: the next turn reads it back first.
          if (!failing) LOG.warn("First-walk region turn is unavailable; retrying", unavailable);
          failing = true;
        }
        if (!worked && closing.await(idleWait.toNanos(), TimeUnit.NANOSECONDS)) return;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      life.set(Life.STOPPED);
    }
  }

  private boolean registrationRevoked() {
    try {
      requireRegistration.run();
      return false;
    } catch (OrdinaryFirstWalkCurrentness.NotServingException refused) {
      return true;
    } catch (StatusRuntimeException answer) {
      if (answer.getStatus().getCode() == Status.Code.FAILED_PRECONDITION) return true;
      throw answer;
    }
  }

  /** Settles the pending batch if there is one, otherwise executes the next accepted command. */
  private boolean turn() {
    var ledger = observe();
    var owner = ledger.owner();
    Batch active = ledger.snapshot().active();
    if (active != null) {
      boolean ours = active.matches(owner);
      if (ours && (active.state() == State.PREPARED || receiving.unsent(active))) {
        var selected = active.command();
        try {
          execute(
              commands
                  .findCanonicalMove(
                      selected.rowId(), selected.transitionId(), selected.finalSessionSha256())
                  .orElseThrow(() -> new IllegalStateException("Selected MOVE is unavailable")));
          return true;
        } catch (RuntimeException failure) {
          if (attemptsAt(selected.rowId()) < MAX_ATTEMPTS) throw failure;
          LOG.warn("Selected MOVE cannot run; asking World to end it", failure);
        }
      }
      recovery.recoverCurrent(serving, serving.movementDeadline());
      return true;
    }
    var next =
        commands.findNextAcceptedCanonicalMove(
            owner.tenantId(), owner.gameInstanceId(), owner.regionId(), owner.regionEpoch());
    if (next.isEmpty()) return false;
    var command = next.orElseThrow();
    try {
      execute(command);
    } catch (RuntimeException failure) {
      if (!refuseUnselected(owner, command)) throw failure;
      LOG.warn("Canonical MOVE refused without effect command={}", command.getCommandId(), failure);
    }
    return true;
  }

  private void execute(GameplayCommand command) {
    receiving.executeOrdinaryDurable(command, parser, serving, batches);
  }

  /** Records NOT_APPLIED only after the ledger proves that no batch ever selected the command. */
  private boolean refuseUnselected(Owner owner, GameplayCommand command) {
    var ledger = observe();
    if (!owner.equals(ledger.owner()) || ledger.snapshot().active() != null) return false;
    if (attemptsAt(command.getId()) < MAX_ATTEMPTS) return false;
    return commands.markAcceptedCommandFailed(
        command.getTenantId(),
        command.getGameInstanceId(),
        command.getCommandId(),
        "CANONICAL_MOVE_UNAVAILABLE",
        "The move could not be planned",
        clock.instant());
  }

  private int attemptsAt(long command) {
    failedAttempts = failingCommand == command ? failedAttempts + 1 : 1;
    failingCommand = command;
    return failedAttempts;
  }

  private CanonicalGameplayRegionExecutionCurrentness.Ledger observe() {
    return serving.observeMovementLedger(batches, Phase.READ, serving.movementDeadline());
  }
}
