package net.firedevops.firemud.gamedesign.service.impl;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Objects;
import java.util.Optional;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.repository.AccountAuthorizedTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.DevInitialDraftCreationRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository.OutcomeStatus;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Unregistered manual initial Draft owner for an explicit dedicated dev installation. */
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Shares the live repositories it coordinates, which cannot be copied.")
public final class DevInitialDraftCreationService {
  /**
   * Must be implemented by the actual authenticated Account reader of an exact durable source order
   * held through authenticated target settlement. A plain currentness snapshot, caller DTO, or
   * tenant creation receipt alone does not implement this contract. No public route provided.
   */
  public interface ProtectedCurrentOrderReader {
    DevOperatorGrant readCurrent(DevOperatorAction action);

    /** The original grant and its hold, also after expiry. It never permits a write. */
    default DevOperatorCustody readOriginal(DevOperatorAction action) {
      throw new IllegalStateException("Original Account order reader required");
    }
  }

  private final GameTenantCreationOriginalOutcomeRepository originals;
  private final GameTenantCreationRepository tenantCreations;
  private final AccountAuthorizedTenantCreationRepository authorizedDispatches;
  private final GameRepository games;
  private final VersionRepository versions;
  private final DevInitialDraftCreationRepository drafts;
  private final ProtectedCurrentOrderReader account;
  private final TransactionTemplate write;

  public DevInitialDraftCreationService(
      boolean enabled,
      String namespace,
      GameTenantCreationOriginalOutcomeRepository originals,
      GameTenantCreationRepository tenantCreations,
      AccountAuthorizedTenantCreationRepository authorizedDispatches,
      GameRepository games,
      VersionRepository versions,
      DevInitialDraftCreationRepository drafts,
      ProtectedCurrentOrderReader account,
      PlatformTransactionManager transactions) {
    if (!enabled || !"playable-dev".equals(namespace)) {
      throw new IllegalArgumentException("Explicit dedicated dev initial Draft creation required");
    }
    this.originals = Objects.requireNonNull(originals);
    this.tenantCreations = Objects.requireNonNull(tenantCreations);
    this.authorizedDispatches = Objects.requireNonNull(authorizedDispatches);
    this.games = Objects.requireNonNull(games);
    this.versions = Objects.requireNonNull(versions);
    this.drafts = Objects.requireNonNull(drafts);
    this.account = Objects.requireNonNull(account);
    write = new TransactionTemplate(Objects.requireNonNull(transactions));
    write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    write.setTimeout(15);
  }

  /** Exact original request replay is read-only; admission is required for new owner writes. */
  public DevInitialDraftCreationReceipt create(DevInitialDraftCreationRequest request) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Initial Draft creation requires no ambient transaction");
    }
    var retained = readCommitted(request);
    var source = request.tenantReceipt();
    if (retained.isPresent()) return retained.orElseThrow();
    if (drafts.readRefusal(request).isPresent()) {
      throw new IllegalStateException("Initial Draft request was already refused");
    }
    // Actual Account order read outside SQL, whose durable source custody remains held
    // through this finite owner-write window; the SQL deferred guard also checks its deadline.
    var grant =
        Objects.requireNonNull(
            account.readCurrent(request.action()), "Protected current Account order required");
    grant.action().requireRequestBytes(request.canonicalBytes());
    if (!request.action().equals(grant.action()) || !drafts.current(grant)) {
      throw new IllegalStateException("Exact current initial Draft Account order required");
    }
    Objects.requireNonNull(
        write.execute(ignored -> {
          authorizedDispatches.applyLocalWriteTimeouts();
          var game = games.findByTenantIdForUpdate(source.sourceGameTenantKey());
          if (game == null
              || !source.canonicalTenantId().equals(game.getCanonicalTenantId())
              || source.sourceGameRowId() != game.getId()) {
            throw new IllegalStateException("Exact genuine Game owner row required");
          }
          var raced = drafts.read(request);
          if (raced.isPresent()) return raced.orElseThrow();
          if (!drafts.current(grant))
            throw new IllegalStateException("Initial Draft order expired before owner write");
          var latest =
              versions.findTopByTenantIdOrderByVersionNumberDesc(source.sourceGameTenantKey());
          if (request.predecessorVersionId() != null) {
            var prior = latest.orElseThrow();
            if (!request.predecessorVersionId().equals(prior.getCanonicalVersionId())
                || !source.canonicalTenantId().equals(prior.getCanonicalTenantId())
                || prior.isScriptOnly()
                || (prior.getVersionState() != VersionLifecycleState.PUBLISHED
                    && prior.getVersionState() != VersionLifecycleState.ACTIVE)) {
              throw new IllegalStateException("Expected the latest published full Version");
            }
            var next = new Version();
            next.setTenantId(source.sourceGameTenantKey());
            next.setVersionNumber(Math.incrementExact(prior.getVersionNumber()));
            next.setNotes(request.notes());
            return drafts.retainSuccessor(request, grant, versions.save(next));
          }
          if (latest.isPresent()) {
            throw new IllegalStateException(
                "Existing Version cannot be adopted into an initial Draft request");
          }
          var claim = drafts.registerSource(request, grant);
          var version = new Version();
          version.setTenantId(source.sourceGameTenantKey());
          version.setVersionNumber(1);
          version.setNotes(request.notes());
          return drafts.retain(request, grant, versions.save(version), claim);
        }));
    // Re-read committed real Version and genesis; return no process-local proposed result.
    return readCommitted(request)
        .orElseThrow(
            () -> new IllegalStateException("Committed initial Draft receipt unavailable"));
  }

  /**
   * Settles a request whose Account grant ran out. The Game row lock orders this against any
   * creation still in progress. If none committed, a retained refusal blocks every later write.
   */
  public DevInitialDraftOutcome resolveExpired(DevInitialDraftCreationRequest request) {
    try {
      var retained = readOutcome(request);
      if (retained.isPresent()) return retained.orElseThrow();
    } catch (DevInitialDraftCreationRepository.OriginalDraftConflictException conflict) {
      // A different initial Draft may have won. Only the authenticated original held
      // order and the locked Game owner below can settle this request, never the winner.
    }
    var custody =
        Objects.requireNonNull(
            account.readOriginal(request.action()), "Original Account order required");
    var grant = custody.grant();
    if (custody.outcome() != DevOperatorCustody.Outcome.HELD
        || !request.action().equals(grant.action())) {
      throw new IllegalStateException("Exact held initial Draft Account order required");
    }
    write.executeWithoutResult(ignored -> {
      authorizedDispatches.applyLocalWriteTimeouts();
      var source = request.tenantReceipt();
      var game = games.findByTenantIdForUpdate(source.sourceGameTenantKey());
      if (game == null
          || !source.canonicalTenantId().equals(game.getCanonicalTenantId())
          || source.sourceGameRowId() != game.getId()) {
        throw new IllegalStateException("Exact genuine Game owner row required");
      }
      if (drafts.readRefusal(request).isEmpty()
          && drafts.readForExpiredResolution(request).isEmpty()) {
        drafts.refuse(request, grant);
      }
    });
    return readOutcome(request)
        .orElseThrow(() -> new IllegalStateException("Initial Draft outcome unavailable"));
  }

  /** The retained receipt or refusal. Absence is unresolved. */
  public Optional<DevInitialDraftOutcome> readOutcome(DevInitialDraftCreationRequest request) {
    requireCommittedSource(request);
    var refused = drafts.readRefusal(request);
    if (refused.isPresent()) return Optional.of(refused.orElseThrow());
    try {
      return drafts.read(request).map(DevInitialDraftOutcome.Created::new);
    } catch (DevInitialDraftCreationRepository.OriginalDraftConflictException conflict) {
      // A refusal can commit after our first read and a different original can then create the
      // tenant's first Draft. Only the exact immutable refusal can reconcile that conflict.
      var raced = drafts.readRefusal(request);
      if (raced.isPresent()) return Optional.of(raced.orElseThrow());
      throw conflict;
    }
  }

  /** Read-only exact target for future authenticated Account settlement. Absence is unresolved. */
  public Optional<DevInitialDraftCreationReceipt> readCommitted(
      DevInitialDraftCreationRequest request) {
    requireCommittedSource(request);
    return drafts.read(request);
  }

  DevInitialDraftCreationReceipt installedDraft(DevInitialDraftCreationRequest request) {
    requireCommittedSource(request);
    return drafts.installedDraft(request);
  }

  private void requireCommittedSource(DevInitialDraftCreationRequest request) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "Initial Draft committed read requires no ambient transaction");
    }
    Objects.requireNonNull(request);
    var source = request.tenantReceipt();
    var original = originals.readCommitted(request.tenantOriginal()).orElseThrow();
    if (original.status() != OutcomeStatus.CREATED
        || !source.operationId().equals(original.creationOperationId())
        || !source.evidenceDigest().equals(original.creationEvidenceDigest())
        || !source.equals(
            tenantCreations
                .read(source.creationRequestId(), source.targetNamespace())
                .orElseThrow())
        || authorizedDispatches.readCommitted(request.tenantOriginal()).isEmpty()) {
      throw new IllegalStateException("Exact previously authorized genuine Game creation required");
    }
  }
}
