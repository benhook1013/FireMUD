package net.firedevops.firemud.gamesession.repository;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.gamedesign.RealmPolicyPublishedEvidence;
import net.firedevops.firemud.common.gamedesign.RealmPolicySource;
import net.firedevops.firemud.common.publication.GameDesignPublicationOperationBinding;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.gamesession.dto.CanonicalRealmCatalogSnapshot;
import net.firedevops.firemud.gamesession.dto.CreateCanonicalRealmCatalogRequest;
import net.firedevops.firemud.gamesession.service.FreshGameSessionTenantAssociation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Local source, tenant and realm catalog preparation for the ordinary first-walk launch, from
 * evidence its caller has read from Game Design. Every write is an exact idempotent owner write, so
 * a repeated call returns the same catalog. It grants no launch authority.
 */
public final class OrdinaryFirstWalkCatalogPreparation {
  private static final String NAMESPACE = OrdinaryFirstWalkLaunchRequest.NAMESPACE;

  private final GameSessionAuthoredWorldSourceRepository sources;
  private final GameSessionFreshTenantAssociationRepository tenants;
  private final GameSessionCanonicalRealmCatalogRepository catalogs;
  private final TransactionTemplate write;

  public OrdinaryFirstWalkCatalogPreparation(
      GameSessionAuthoredWorldSourceRepository sources,
      GameSessionFreshTenantAssociationRepository tenants,
      GameSessionCanonicalRealmCatalogRepository catalogs,
      PlatformTransactionManager transactions) {
    this.sources = Objects.requireNonNull(sources, "sources");
    this.tenants = Objects.requireNonNull(tenants, "tenants");
    this.catalogs = Objects.requireNonNull(catalogs, "catalogs");
    write = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
    write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public record Prepared(
      FreshGameSessionTenantAssociation tenant, CanonicalRealmCatalogSnapshot catalog) {}

  public Prepared prepare(
      OrdinaryFirstWalkLaunchRequest request,
      AuthoredWorldSourceEvidence source,
      FreshTenantCreationEvidence creation,
      PublishedRealmEntryPolicySetEvidence publishedPolicies) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable();
    }
    var policy = requireMatching(request, source, creation, publishedPolicies);
    var publication = publishedSet(publishedPolicies);
    record Intake(
        GameSessionAuthoredWorldSourceRepository.IntakeReceipt source,
        FreshGameSessionTenantAssociation tenant) {}
    var intake =
        Objects.requireNonNull(
            write.execute(status -> {
              var stored = sources.register(operationId(request, "source"), source);
              return new Intake(
                  stored,
                  tenants.associateFresh(
                      operationId(request, "tenant"), NAMESPACE, stored, creation));
            }));
    if (!source.equals(intake.source().source())) throw unavailable();
    var catalogRequest =
        new CreateCanonicalRealmCatalogRequest(
            operationId(request, "catalog"),
            NAMESPACE,
            request.canonicalTenantId(),
            intake.source().operationId(),
            policy.realmSlug(),
            policy.realmDisplayName(),
            true,
            true,
            policy.stateScope().name(),
            policy.entryPolicy().name(),
            null,
            null);
    // The catalog owner verifies the complete published policy set before and under its locks.
    var prepared = catalogs.prepareInitialPublicProduction(catalogRequest, publication);
    write.executeWithoutResult(status -> catalogs.createInitialPublicProduction(prepared));
    var catalog =
        catalogs
            .readByRequest(NAMESPACE, catalogRequest.requestId())
            .orElseThrow(OrdinaryFirstWalkCatalogPreparation::unavailable);
    if (catalog.isRunOwnedFixture()
        || !request.canonicalTenantId().equals(catalog.tenantId())
        || !request.realmSlug().equals(catalog.realmSlug())
        || !request.worldSlug().equals(catalog.worldSlug())
        || !intake.source().equals(catalog.sourceIntakeReceipt())) {
      throw unavailable();
    }
    return new Prepared(intake.tenant(), catalog);
  }

  /** Requires one visible public realm of exactly the requested, freshly authored release. */
  static RealmEntryPolicy requireMatching(
      OrdinaryFirstWalkLaunchRequest request,
      AuthoredWorldSourceEvidence source,
      FreshTenantCreationEvidence creation,
      PublishedRealmEntryPolicySetEvidence publication) {
    if (!NAMESPACE.equals(source.targetNamespace())
        || !NAMESPACE.equals(creation.targetNamespace())
        || !request.sourceOperationId().equals(source.operationId())
        || !request.worldSlug().equals(source.worldSlug())
        || !request.canonicalTenantId().equals(source.canonicalTenantId())
        || !request.canonicalTenantId().equals(creation.canonicalTenantId())
        || !request.tenantCreationRequestId().equals(creation.creationRequestId())
        || !request.tenantCreationRequestDigest().equals(creation.requestDigest())
        || source.sourceGameRowId() != creation.sourceGameRowId()
        || !source.sourceGameTenantKey().equals(creation.sourceGameTenantKey())
        || !"NEW_GAME_ROW".equals(source.provenanceKind())
        || !"NEW_GAME_ROW".equals(creation.provenanceKind())) {
      throw unavailable();
    }
    var target = publication.requireValidDigest().target();
    if (!request.canonicalTenantId().equals(target.canonicalTenantId())
        || !request.canonicalVersionId().equals(target.canonicalVersionId())
        || source.sourceGameRowId() != target.sourceGameRowId()
        || !source.sourceGameTenantKey().equals(target.sourceGameTenantKey())
        || !"NEW_GAME_ROW".equals(target.sourceProvenanceKind())
        || !request.publishWorkflowId().equals(publication.publishWorkflowId())
        || !request.publishedReleaseDigest().equals(publication.publishedReleaseBundleDigest())) {
      throw unavailable();
    }
    var operation = GameDesignPublicationOperationBinding.fromStored(publication.operationBytes());
    if (!NAMESPACE.equals(operation.world().request().targetNamespace())
        || !request.creatorAccountId().equals(operation.account().input().actorAccountId())) {
      throw unavailable();
    }
    var candidates =
        publication.policies().stream()
            .map(item -> item.policy())
            .filter(policy -> policy.visible() && policy.publicProduction())
            .toList();
    if (candidates.size() != 1) throw unavailable();
    var policy = candidates.getFirst();
    if (!"SHARED".equals(policy.stateScope().name())
        || !"PRESEEDED_ONLY".equals(policy.entryPolicy().name())
        || !request.realmSlug().equals(policy.realmSlug())
        || !request.worldSlug().equals(policy.worldSlug())
        || !source.worldDisplayName().equals(policy.worldDisplayName())) {
      throw unavailable();
    }
    return policy;
  }

  /** The same published facts in the catalog owner's carrier, which revalidates its digest. */
  private static RealmPolicyPublishedEvidence.PublishedSet publishedSet(
      PublishedRealmEntryPolicySetEvidence evidence) {
    return new RealmPolicyPublishedEvidence.PublishedSet(
        evidence.target(),
        evidence.versionNumber(),
        evidence.sourceCommitId(),
        evidence.sourceEpoch(),
        evidence.publishedReleaseBundleRef(),
        evidence.publishedReleaseBundleDigest(),
        evidence.publishWorkflowId(),
        evidence.manifestHash(),
        evidence.publicationVersionStateEpoch(),
        evidence.operationBytes(),
        evidence.captureBytes(),
        evidence.terminalEvidenceBytes(),
        evidence.policyCount(),
        evidence.policySetDigest(),
        evidence.policies().stream()
            .map(item ->
                new RealmPolicyPublishedEvidence.Policy(
                    item.policyId(),
                    new RealmPolicySource.Policy(
                        item.sourceCommitId(),
                        item.sourceRevisionId(),
                        item.logicalRevisionId(),
                        item.policy()),
                    item.policyDigest()))
            .toList());
  }

  /** One world has one source, tenant and catalog here, so a new launch of it reuses them. */
  private static UUID operationId(OrdinaryFirstWalkLaunchRequest request, String purpose) {
    return UUID.nameUUIDFromBytes(
        ("ordinary-first-walk-catalog/v1:" + purpose + ":" + request.sourceOperationId())
            .getBytes(StandardCharsets.UTF_8));
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact ordinary first-walk catalog preparation unavailable");
  }
}
