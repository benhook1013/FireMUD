package net.firedevops.firemud.gamesession.service;

import io.grpc.Context;
import io.grpc.Deadline;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.logging.FailureCauses;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayLoginAccountClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginDisposalResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginJournalSnapshot;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository.JournalConflictException;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository.JournalUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unregistered original LOGIN cleanup orchestration. No Authenticate dispatch/replay, credential
 * reconstruction, live context installation, admission or wire success is offered. Ordinary secret
 * loss is cleanup-only; terminal receipt retention belongs to the journal.
 */
public final class InitialGameplayLoginCleanupOwner {
  private static final Logger LOG = LoggerFactory.getLogger(InitialGameplayLoginCleanupOwner.class);

  private static final int PAGE = 64;

  /** Originals whose abandonment never became durable. Non-secret, and lost with this process. */
  private final Set<InitialGameplayLoginAttemptCoordinates> unrecorded =
      Collections.synchronizedSet(new LinkedHashSet<>());

  private final InitialGameplayLoginCoordinationJournalRepository journal;
  private final InitialGameplayLoginAttemptClosure closure;
  private final CanonicalGameplayLoginAccountClient account;
  private final TransactionTemplate transaction;

  public InitialGameplayLoginCleanupOwner(
      InitialGameplayLoginCoordinationJournalRepository journal,
      InitialGameplayLoginAttemptClosure closure,
      CanonicalGameplayLoginAccountClient account,
      PlatformTransactionManager transactionManager) {
    this.journal = Objects.requireNonNull(journal, "journal");
    this.closure = Objects.requireNonNull(closure, "closure");
    this.account = Objects.requireNonNull(account, "account");
    transaction =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /**
   * Commit and independently read back coordinates before a future credential dispatcher could use
   * them. This parcel has no such dispatcher: the snapshot is not permission to Authenticate.
   */
  public InitialGameplayLoginJournalSnapshot reserve(
      InitialGameplayLoginAttemptCoordinates coordinates) {
    requireNoTransaction();
    var reserved = transaction.execute(status -> journal.reserve(coordinates));
    requireSnapshot(coordinates, reserved);
    return committed(coordinates);
  }

  /**
   * Keeps only the minimal verified original witness, including late evidence after abandonment.
   */
  public InitialGameplayLoginJournalSnapshot recordVerifiedResult(
      InitialGameplayLoginAttemptCoordinates coordinates, CanonicalGameplayLoginResult result) {
    requireNoTransaction();
    var written = transaction.execute(status -> journal.recordVerifiedResult(coordinates, result));
    requireSnapshot(coordinates, written);
    var readback = committed(coordinates);
    if (!readback.verifiedWitness().equals(written.verifiedWitness())) {
      throw new JournalUnavailableException();
    }
    return readback;
  }

  /**
   * Irreversibly abandon, exclude original late installers, then replay exact Account retirement. A
   * retained terminal receipt never skips closure or the new Account call. HELD/PENDING preserve
   * the original coordinates and earlier receipt, with no claim that a marker is currently present.
   */
  public CleanupObservation abandonAndRetire(InitialGameplayLoginAttemptCoordinates coordinates) {
    return abandonAndRetire(coordinates, null);
  }

  private CleanupObservation abandonAndRetire(
      InitialGameplayLoginAttemptCoordinates coordinates, SweepRun sweep) {
    Objects.requireNonNull(coordinates, "coordinates");
    requireNoTransaction();
    Optional<InitialGameplayLoginDisposalResult> retainedReceipt = Optional.empty();
    boolean recorded = false;
    try {
      var abandoned = transaction.execute(status -> journal.abandon(coordinates));
      requireSnapshot(coordinates, abandoned);
      var readback = committed(coordinates);
      retainedReceipt = readback.retainedReceipt();
      if (!readback.abandoned()) {
        throw new JournalUnavailableException();
      }
      recorded = true;
      unrecorded.remove(coordinates);
      Optional<InitialGameplayLoginDisposalResult> previous = retainedReceipt;
      var observation =
          closure
              .withAcknowledgedClosure(
                  coordinates,
                  acknowledged ->
                      retireWithinQualifiedClosure(coordinates, acknowledged, previous, sweep))
              .orElseGet(() -> held(coordinates, previous));
      if (terminal(observation)) forget(coordinates);
      return observation;
    } catch (RuntimeException unavailableOrConflicting) {
      // No potentially sensitive transport/SQL/parser diagnostics become retained evidence.
      String reason =
          unavailableOrConflicting instanceof JournalConflictException ? "CONFLICT" : "UNAVAILABLE";
      LOG.warn(
          "Initial LOGIN cleanup operation=ABANDON_AND_RETIRE reason={} causes={}",
          reason,
          FailureCauses.of(unavailableOrConflicting));
      if (unavailableOrConflicting instanceof JournalConflictException) {
        unrecorded.remove(coordinates);
      } else if (!recorded) {
        unrecorded.add(coordinates);
      }
      return held(coordinates, retainedReceipt);
    }
  }

  /** Count only the attempted retirements that still need work. */
  public int resumeUnfinished() {
    requireNoTransaction();
    // The Account client also caps its RPC and same-deadline retry at the caller's deadline.
    try (var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
        var budget = Context.current().withDeadlineAfter(5, TimeUnit.SECONDS, timer)) {
      var previous = budget.attach();
      try {
        return drain(budget.getDeadline());
      } finally {
        budget.detach(previous);
      }
    }
  }

  int drain(Deadline deadline) {
    requireNoTransaction();
    var sweep = new SweepRun(deadline);
    // Rotate failed local writes without copying the entire backlog or starving the durable queue.
    List<InitialGameplayLoginAttemptCoordinates> local;
    synchronized (unrecorded) {
      local = unrecorded.stream().limit(PAGE / 4).toList();
      for (var original : local) {
        unrecorded.remove(original);
        unrecorded.add(original);
      }
    }
    int remaining = 0;
    for (var coordinates : local) {
      if (sweep.stopped()) return remaining;
      if (neverReserved(coordinates)) {
        unrecorded.remove(coordinates);
        continue;
      }
      if (sweep.stopped()) return remaining;
      if (!terminal(abandonAndRetire(coordinates, sweep))) remaining++;
    }

    int limit = PAGE - local.size();
    while (!sweep.stopped()) {
      var page = journal.claimDueAbandonments(limit);
      for (int i = 0; i < page.size(); i++) {
        if (sweep.stopped()) {
          // A single bad original must not keep taking the first turn on every retry.
          if (sweep.accountUnavailable) journal.releaseUnattempted(page.subList(i, page.size()));
          return remaining;
        }
        var coordinates = page.get(i).coordinates();
        if (!local.contains(coordinates) && !terminal(abandonAndRetire(coordinates, sweep))) {
          remaining++;
        }
      }
      if (page.size() < limit) break;
      limit = PAGE;
    }
    return remaining;
  }

  private void forget(InitialGameplayLoginAttemptCoordinates coordinates) {
    try {
      closure.forget(coordinates);
    } catch (RuntimeException unavailable) {
      LOG.warn("Initial LOGIN cleanup operation=FORGET causes={}", FailureCauses.of(unavailable));
    }
  }

  private static final class SweepRun {
    private final Deadline deadline;
    private boolean accountUnavailable;

    SweepRun(Deadline deadline) {
      this.deadline = deadline;
    }

    boolean stopped() {
      return accountUnavailable
          || deadline.isExpired()
          || Context.current().isCancelled()
          || Thread.currentThread().isInterrupted();
    }
  }

  /** Account is asked only after a reservation was read back, so without one nothing is left. */
  private boolean neverReserved(InitialGameplayLoginAttemptCoordinates coordinates) {
    try {
      return journal.readCommitted(coordinates).isEmpty();
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  private static boolean terminal(CleanupObservation observation) {
    return observation.status() == Status.ACCOUNT_RETIRED
        || observation.status() == Status.ACCOUNT_NO_TOKEN
        || observation.status() == Status.ACCOUNT_EXPIRED;
  }

  private CleanupObservation retireWithinQualifiedClosure(
      InitialGameplayLoginAttemptCoordinates coordinates,
      InitialGameplayLoginAttemptClosure.AcknowledgedClosure acknowledged,
      Optional<InitialGameplayLoginDisposalResult> previous,
      SweepRun sweep) {
    requireNoTransaction();
    if (acknowledged == null || !coordinates.equals(acknowledged.coordinates())) {
      throw new JournalConflictException();
    }
    var frozen = transaction.execute(status -> journal.freezeRetirementRequest(coordinates));
    requireSnapshot(coordinates, frozen);
    var readback = committed(coordinates);
    var request = readback.frozenRetirementRequest().orElseThrow(JournalUnavailableException::new);
    if (!readback.abandoned()
        || !frozen.frozenRetirementRequest().filter(request::equals).isPresent()) {
      throw new JournalUnavailableException();
    }
    // Closure qualification is still owned by the adapter; no SQL transaction spans Account.
    requireNoTransaction();
    if (sweep != null && sweep.stopped()) return held(coordinates, previous);
    InitialGameplayLoginDisposalResult receipt;
    try {
      receipt = account.retireInitialGameplayLogin(request);
    } catch (RuntimeException unavailable) {
      // A missing Redis context holds only that original. An unanswered RPC stops this run.
      if (sweep != null) sweep.accountUnavailable = true;
      throw unavailable;
    }
    requireReceipt(coordinates, readback.retainedReceipt(), receipt);
    var written =
        transaction.execute(status -> journal.recordDisposalReceipt(coordinates, receipt));
    requireSnapshot(coordinates, written);
    var retained = committed(coordinates);
    if (!retained.retainedReceipt().filter(receipt::equals).isPresent()) {
      throw new JournalUnavailableException();
    }
    return new CleanupObservation(
        coordinates,
        switch (receipt.disposition()) {
          case PENDING -> Status.ACCOUNT_PENDING;
          case RETIRED -> Status.ACCOUNT_RETIRED;
          case NO_TOKEN -> Status.ACCOUNT_NO_TOKEN;
          case EXPIRED -> Status.ACCOUNT_EXPIRED;
        },
        previous,
        Optional.of(receipt));
  }

  private InitialGameplayLoginJournalSnapshot committed(
      InitialGameplayLoginAttemptCoordinates coordinates) {
    requireNoTransaction();
    var snapshot = journal.readCommitted(coordinates).orElseThrow(JournalUnavailableException::new);
    requireSnapshot(coordinates, snapshot);
    return snapshot;
  }

  private static void requireSnapshot(
      InitialGameplayLoginAttemptCoordinates coordinates,
      InitialGameplayLoginJournalSnapshot snapshot) {
    if (snapshot == null || !coordinates.equals(snapshot.coordinates())) {
      throw new JournalUnavailableException();
    }
  }

  private static void requireReceipt(
      InitialGameplayLoginAttemptCoordinates coordinates,
      Optional<InitialGameplayLoginDisposalResult> previous,
      InitialGameplayLoginDisposalResult receipt) {
    if (receipt == null
        || !coordinates.requestId().equals(receipt.requestId())
        || !coordinates.callerContextId().equals(receipt.callerContextId())) {
      throw new JournalConflictException();
    }
    previous.ifPresent(value -> {
      if (!value.disposalOperationId().equals(receipt.disposalOperationId())
          || value.disposition() != InitialGameplayLoginDisposalResult.Disposition.PENDING
              && !value.equals(receipt)) {
        throw new JournalConflictException();
      }
    });
  }

  private static void requireNoTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new JournalUnavailableException();
    }
  }

  private static CleanupObservation held(
      InitialGameplayLoginAttemptCoordinates coordinates,
      Optional<InitialGameplayLoginDisposalResult> previous) {
    return new CleanupObservation(coordinates, Status.HELD, previous, Optional.empty());
  }

  public enum Status {
    HELD,
    ACCOUNT_PENDING,
    ACCOUNT_RETIRED,
    ACCOUNT_NO_TOKEN,
    ACCOUNT_EXPIRED
  }

  /**
   * Historical receipt and this call's acknowledged observation remain separate and non-admitting.
   */
  public record CleanupObservation(
      InitialGameplayLoginAttemptCoordinates coordinates,
      Status status,
      Optional<InitialGameplayLoginDisposalResult> priorRetainedReceipt,
      Optional<InitialGameplayLoginDisposalResult> currentCallReceipt) {
    public CleanupObservation {
      Objects.requireNonNull(coordinates, "coordinates");
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(priorRetainedReceipt, "priorRetainedReceipt");
      Objects.requireNonNull(currentCallReceipt, "currentCallReceipt");
    }
  }
}
