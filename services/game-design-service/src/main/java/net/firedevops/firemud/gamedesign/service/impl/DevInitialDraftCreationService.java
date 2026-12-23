package net.firedevops.firemud.gamedesign.service.impl;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Objects;
import java.util.Optional;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.gamedesign.entity.Version;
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
    if (request.schemaVersion() != 2) {
      throw new IllegalArgumentException("New initial Draft requires a v2 source-bound request");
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
          if (versions
              .findTopByTenantIdOrderByVersionNumberDesc(source.sourceGameTenantKey())
              .isPresent()) {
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

  /** Read-only exact target for future authenticated Account settlement. Absence is unresolved. */
  public Optional<DevInitialDraftCreationReceipt> readCommitted(
      DevInitialDraftCreationRequest request) {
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
    return drafts.read(request);
  }
}
