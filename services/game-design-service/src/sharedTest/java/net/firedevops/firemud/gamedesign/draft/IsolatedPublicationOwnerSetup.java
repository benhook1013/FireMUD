package net.firedevops.firemud.gamedesign.draft;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.gamedesign.AssetSource;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionBinding;
import net.firedevops.firemud.gamedesign.entity.PublishAttempt;
import net.firedevops.firemud.gamedesign.entity.PublishedReleaseBundle;
import net.firedevops.firemud.gamedesign.entity.VersionAssetArtifact;
import net.firedevops.firemud.gamedesign.model.PublishAttemptStatus;
import net.firedevops.firemud.gamedesign.model.PublishType;
import net.firedevops.firemud.gamedesign.model.VersionAssetArtifactState;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperation;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationRepository;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.publication.IsolatedPublicationOperationFixtures;
import net.firedevops.firemud.gamedesign.publication.RealmPolicySource;
import net.firedevops.firemud.gamedesign.repository.PublishAttemptRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetArtifactRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPublicationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.impl.PublishedWorldSelectorFixtures;
import org.jooq.DSLContext;

/**
 * ISOLATED upstream authority; executes actual GD synchronized selection/attempt/operation writes.
 */
public final class IsolatedPublicationOwnerSetup {
  private IsolatedPublicationOwnerSetup() {}

  /** Fixture-only visibility advance; supplied owner authority remains explicitly isolated. */
  public static void advanceIsolatedVisibility(
      DSLContext dsl,
      DraftCommitBinding binding,
      List<DraftCommitCoordinatorRepository.OwnerOutcome> outcomes) {
    new DraftCommitCoordinatorRepository(dsl)
        .advanceVisibilityFence(
            binding, new DraftCommitCoordinatorRepository.CoordinatorProof(binding, outcomes));
  }

  /** Actual joined source captures; supplied remote owner authority remains explicitly isolated. */
  public static void advanceIsolatedSourceVisibility(
      DSLContext dsl,
      DraftCommitBinding binding,
      List<DraftCommitCoordinatorRepository.OwnerOutcome> outcomes) {
    new DraftCommitCoordinatorRepository(dsl)
        .advanceSourceVisibilityFence(
            binding, new DraftCommitCoordinatorRepository.CoordinatorProof(binding, outcomes));
  }

  /**
   * Caller supplies a writable READ_COMMITTED owner transaction and an actual Draft target/epoch.
   */
  public static GameDesignPublicationOperation retain(
      DSLContext dsl, DraftCommitBinding.TargetProof target, long draftEpoch) throws Exception {
    return retain(dsl, target, draftEpoch, "ISOLATED owner transaction proof");
  }

  public static GameDesignPublicationOperation retain(
      DSLContext dsl, DraftCommitBinding.TargetProof target, long draftEpoch, String notes)
      throws Exception {
    return retain(dsl, target, draftEpoch, notes, false);
  }

  /**
   * Explicit pre-V56 owner history fixture. The real coordinator, selection, attempt and operation
   * writes retain original v1 framing; enabled storage guards reject this method after V56.
   * Stipulated upstream values never provide historical inventory or fresh v2 authority.
   */
  public static GameDesignPublicationOperation retainHistoricalV1PreV56(
      DSLContext dsl, DraftCommitBinding.TargetProof target, long draftEpoch) throws Exception {
    return retain(
        dsl, target, draftEpoch, "ISOLATED retained pre-V56 owner history", false, null, true);
  }

  /** The full commit behind a retained operation, read back from the coordinator's own rows. */
  public static DraftCommitBinding selectedCommit(
      DSLContext dsl, GameDesignPublicationOperation operation) {
    return selectedCommit(dsl, operation.account().input().selection().selectedCommit());
  }

  public static DraftCommitBinding selectedCommit(
      DSLContext dsl, DraftCommitBinding.Reference selected) {
    return new DraftCommitCoordinatorRepository(dsl)
        .read(selected.target(), selected.requestId())
        .orElseThrow()
        .binding();
  }

  /** Actual source inheritance precedes selection; only the remote owner inputs are isolated. */
  public static GameDesignPublicationOperation retainSourceBacked(
      DSLContext dsl, DraftCommitBinding.TargetProof target, long draftEpoch) throws Exception {
    return retain(dsl, target, draftEpoch, "ISOLATED remote owner transaction proof", true);
  }

  /** Actual source inheritance precedes selection; this does not freeze selected source. */
  public static GameDesignPublicationOperation retainSourceBacked(
      DSLContext dsl, DraftCommitBinding.TargetProof target, long draftEpoch, String notes)
      throws Exception {
    return retain(dsl, target, draftEpoch, notes, true);
  }

  /** Resolve and retain the exact current authored or genesis source base for this fixture. */
  public static GameDesignPublicationOperation retainSourceBacked(
      DSLContext dsl,
      DraftCommitBinding.TargetProof target,
      long draftEpoch,
      String notes,
      String sourceBaseReference)
      throws Exception {
    return retain(
        dsl,
        target,
        draftEpoch,
        notes,
        true,
        Objects.requireNonNull(sourceBaseReference, "sourceBaseReference"));
  }

  /**
   * Finalizer-only fixture: author a complete minimal policy, select a later World-only commit, and
   * freeze both exact selected source captures in the caller-owned owner transaction.
   */
  public static GameDesignPublicationOperation retainFrozenSourceBacked(
      DSLContext dsl, DraftCommitBinding.TargetProof target, long draftEpoch, String notes)
      throws Exception {
    return retainFrozenSourceBacked(dsl, target, draftEpoch, notes, List.of());
  }

  /** Actual owner rows must already exist before the reviewed policy/asset source commit. */
  public static GameDesignPublicationOperation retainFrozenSourceBacked(
      DSLContext dsl,
      DraftCommitBinding.TargetProof target,
      long draftEpoch,
      String notes,
      List<OrdinaryAsset> ordinaryAssets)
      throws Exception {
    String authoredPolicyCommit = retainPublicProductionPolicy(dsl, target, ordinaryAssets);
    GameDesignPublicationOperation operation =
        retain(dsl, target, draftEpoch, notes, true, authoredPolicyCommit);
    new GameDesignPublicationOperationRepository(dsl).reserveSourceBacked(operation);
    return operation;
  }

  /**
   * Isolated GDS transaction fixture with a fresh stipulated selected-full World schema-4 input.
   * The World evidence remains stipulated and is not native producer or freeze proof.
   */
  public static GameDesignPublicationOperation retainFrozenSourceBackedSelectedFull(
      DSLContext dsl,
      DraftCommitBinding.TargetProof target,
      long draftEpoch,
      String notes,
      List<OrdinaryAsset> ordinaryAssets)
      throws Exception {
    String authoredPolicyCommit = retainPublicProductionPolicy(dsl, target, ordinaryAssets);
    GameDesignPublicationOperation operation =
        retain(dsl, target, draftEpoch, notes, true, authoredPolicyCommit, false, true);
    new GameDesignPublicationOperationRepository(dsl).reserveSourceBacked(operation);
    return operation;
  }

  /** Fixture input from an actual same-tenant game_assets row, not publication authority. */
  public record OrdinaryAsset(long assetRowId, String usageKey) {
    public OrdinaryAsset {
      if (assetRowId <= 0 || usageKey == null || usageKey.isBlank()) {
        throw new IllegalArgumentException("Exact ordinary asset row and usage key are required");
      }
    }
  }

  private static GameDesignPublicationOperation retain(
      DSLContext dsl,
      DraftCommitBinding.TargetProof target,
      long draftEpoch,
      String notes,
      boolean captureSources)
      throws Exception {
    return retain(dsl, target, draftEpoch, notes, captureSources, null);
  }

  private static GameDesignPublicationOperation retain(
      DSLContext dsl,
      DraftCommitBinding.TargetProof target,
      long draftEpoch,
      String notes,
      boolean captureSources,
      String sourceBaseReference)
      throws Exception {
    return retain(dsl, target, draftEpoch, notes, captureSources, sourceBaseReference, false);
  }

  private static GameDesignPublicationOperation retain(
      DSLContext dsl,
      DraftCommitBinding.TargetProof target,
      long draftEpoch,
      String notes,
      boolean captureSources,
      String sourceBaseReference,
      boolean historicalV1)
      throws Exception {
    return retain(
        dsl, target, draftEpoch, notes, captureSources, sourceBaseReference, historicalV1, false);
  }

  private static GameDesignPublicationOperation retain(
      DSLContext dsl,
      DraftCommitBinding.TargetProof target,
      long draftEpoch,
      String notes,
      boolean captureSources,
      String sourceBaseReference,
      boolean historicalV1,
      boolean selectedFullWorld)
      throws Exception {
    var sources = new GameDesignSourceRepository(dsl);
    var reviewed = new GameDesignReviewedBaseRepository(dsl);
    var evidence =
        captureSources
            ? reviewed.resolve(
                target,
                DraftBaseReference.parse(
                    sourceBaseReference == null
                        ? "genesis:"
                            + sources.readGenesis(target).orElseThrow().policy().receiptId()
                        : sourceBaseReference))
            : null;
    var seed =
        selectedFullWorld
            ? IsolatedPublicationOperationFixtures.freshSelectedFull(
                target, evidence.reference().canonicalValue())
            : captureSources
                ? IsolatedPublicationOperationFixtures.fresh(
                    target, evidence.reference().canonicalValue())
                : IsolatedPublicationOperationFixtures.fresh(target);
    var seedWorld = seed.world();
    var draft =
        IsolatedPublicationOperationFixtures.selectedCommit(
            seed,
            evidence == null
                ? PublishedWorldSelectorFixtures.DEFAULT_BASE_REFERENCE
                : evidence.reference().canonicalValue());
    var coordinator = new DraftCommitCoordinatorRepository(dsl);
    // The original Draft Account/World result is stipulated upstream fixture evidence, not a new
    // GD Draft-authorization operation or live Account authority issued by this helper.
    if (captureSources) {
      sources.claimReviewed(draft, evidence);
    } else {
      coordinator.claim(draft);
    }
    coordinator.claimApplicationSlot(draft);
    var epochs =
        draft.affectedUnits().stream()
            .map(unit ->
                new DraftCommitCoordinatorRepository.AppliedEpoch(
                    unit.aggregateType(),
                    unit.aggregateId(),
                    unit.scopeType(),
                    unit.scopeId(),
                    unit.expectedEpoch(),
                    new BigInteger(unit.expectedEpoch()).add(BigInteger.ONE).toString()))
            .toList();
    var outcome =
        new DraftCommitCoordinatorRepository.OwnerOutcome(
            DraftCommitBinding.Owner.WORLD_MANAGEMENT,
            DraftCommitCoordinatorRepository.OwnerStatus.APPLIED,
            draft.commitId(),
            draft.digest(),
            "ISOLATED-world-applied",
            PublishedWorldSelectorFixtures.appliedResultBytes(draft),
            epochs);
    coordinator.markOwnerInProgress(draft, DraftCommitBinding.Owner.WORLD_MANAGEMENT);
    coordinator.recordOwnerOutcome(draft, outcome);
    var proof = new DraftCommitCoordinatorRepository.CoordinatorProof(draft, List.of(outcome));
    if (captureSources) {
      coordinator.advanceSourceVisibilityFence(draft, proof);
      sources.captureSynchronized(draft);
    } else {
      coordinator.advanceVisibilityFence(draft, proof);
    }
    coordinator.releaseApplicationSlot(draft);
    var selection =
        new AuthoredDraftPublishSelectionRepository(dsl, coordinator)
            .reserve(
                new AuthoredDraftPublishSelection.PublishIntent(
                    target.canonicalTenantId(),
                    target.canonicalVersionId(),
                    java.util.UUID.randomUUID().toString(),
                    Long.toString(draftEpoch),
                    notes,
                    draft.requestId(),
                    draft.commitId(),
                    draft.digest()))
            .selection();
    var selectedBinding =
        AuthoredDraftPublishSelectionBinding.fromStored(
            selection.canonicalJson(), selection.digest());
    var operation =
        historicalV1
            ? IsolatedPublicationOperationFixtures.historicalV1ForSelection(
                selectedBinding, seedWorld)
            : selectedFullWorld
                ? IsolatedPublicationOperationFixtures.forSelectedFullSelection(
                    selectedBinding, seedWorld)
                : IsolatedPublicationOperationFixtures.forSelection(selectedBinding, seedWorld);
    var attempt = new PublishAttempt();
    attempt.setTenantId(target.gameDesignVersionTenantKey());
    attempt.setPublishWorkflowId(operation.workflowId());
    attempt.setPublishType(PublishType.FULL_VERSION);
    attempt.setVersionId(target.gameDesignVersionRowId());
    var versionRow =
        dsl.fetchOne(
            "SELECT version_number FROM version WHERE id = ?", target.gameDesignVersionRowId());
    if (versionRow == null) {
      throw new IllegalStateException("Selected authored Version row is absent");
    }
    attempt.setVersionNumber(versionRow.get(0, Integer.class));
    attempt.setRequestDigest(selection.digest());
    new PublishAttemptRepository(dsl).save(attempt);
    GameDesignPublicationOperationRepository operations =
        new GameDesignPublicationOperationRepository(dsl);
    operations.reserve(operation);
    return operation;
  }

  private static String retainPublicProductionPolicy(
      DSLContext dsl, DraftCommitBinding.TargetProof target, List<OrdinaryAsset> ordinaryAssets) {
    var sources = new GameDesignSourceRepository(dsl);
    var genesis = sources.readGenesis(target).orElseThrow();
    String baseReference = "genesis:" + genesis.policy().receiptId();
    var revisions = new ArrayList<RevisionPayload>();
    revisions.add(
        new RevisionPayload(
            "0",
            UUID.randomUUID(),
            Owner.GAME_DESIGN_CONTROL_PLANE,
            "{\"revisionKind\":\"REALM_ENTRY_POLICY\","
                + "\"logicalRevisionId\":\"isolated-finalizer-main\","
                + "\"policy\":{\"schemaVersion\":1,\"worldSlug\":\"world\","
                + "\"worldDisplayName\":\"World\",\"realmSlug\":\"main\","
                + "\"realmDisplayName\":\"Main\",\"visible\":true,"
                + "\"publicProduction\":true,\"stateScope\":\"SHARED\","
                + "\"entryPolicy\":\"PRESEEDED_ONLY\"}}"));
    var affected = new ArrayList<AffectedUnit>();
    affected.add(
        new AffectedUnit(
            Owner.GAME_DESIGN_CONTROL_PLANE,
            RealmPolicySource.SCOPE,
            target.canonicalVersionId().toString(),
            RealmPolicySource.SCOPE,
            "effective",
            "0"));
    for (OrdinaryAsset asset : List.copyOf(ordinaryAssets)) {
      revisions.add(
          new RevisionPayload(
              Integer.toString(revisions.size()),
              UUID.randomUUID(),
              Owner.GAME_DESIGN_CONTROL_PLANE,
              AssetSource.upsertPayload(
                  Long.toString(asset.assetRowId()),
                  asset.usageKey(),
                  AssetSource.Requiredness.REQUIRED)));
    }
    if (!ordinaryAssets.isEmpty()) {
      affected.add(
          new AffectedUnit(
              Owner.GAME_DESIGN_CONTROL_PLANE,
              AssetSource.SCOPE,
              target.canonicalVersionId().toString(),
              AssetSource.SCOPE,
              AssetSource.SCOPE_ID,
              "0"));
    }
    var binding =
        DraftCommitBinding.create(
            target, UUID.randomUUID(), UUID.randomUUID(), baseReference, revisions, affected);
    var reviewed = new GameDesignReviewedBaseRepository(dsl);
    sources.claimReviewed(
        binding, reviewed.resolve(target, DraftBaseReference.parse(baseReference)));
    var coordinator = new DraftCommitCoordinatorRepository(dsl);
    coordinator.claimApplicationSlot(binding);
    coordinator.markOwnerInProgress(binding, Owner.GAME_DESIGN_CONTROL_PLANE);
    var applied = sources.apply(binding);
    coordinator.advanceSourceVisibilityFence(
        binding,
        new DraftCommitCoordinatorRepository.CoordinatorProof(
            binding, List.of(applied.ownerOutcome())));
    sources.captureSynchronized(binding);
    coordinator.releaseApplicationSlot(binding);
    return binding.commitId().toString();
  }

  /** Storage fixture commit only; does not substitute for actual command finalization proof. */
  public static PublishedReleaseBundle commitStorage(
      DSLContext dsl,
      VersionRepository versions,
      GameDesignPublicationOperation operation,
      Supplier<PublishedReleaseBundle> releaseWrite) {
    var attempts = new PublishAttemptRepository(dsl);
    var attempt = attempts.findByPublishWorkflowIdForUpdate(operation.workflowId()).orElseThrow();
    if (attempt.getStatus() == PublishAttemptStatus.SUCCEEDED) {
      attempts.requirePublishedOperation(attempt);
      return releaseWrite.get();
    }
    attempts.requirePublicationPending(attempt);
    var version =
        versions
            .findByTenantIdAndIdForUpdate(operation.tenantKey(), operation.versionId())
            .orElseThrow();
    var snapshot =
        new VersionAssetPublicationRepository(dsl)
            .freezeOrReadSnapshot(operation.tenantKey(), version.getVersionNumber());
    PublishedReleaseBundle bundle = releaseWrite.get();
    if (snapshot.versionId() != operation.versionId()
        || !snapshot.items().isEmpty()
        || bundle.getManifestSchemaVersion() == null
        || bundle.getManifestSchemaVersion() != 1
        || !"[]".equals(bundle.getArtifactDigestsJson())
        || !"[]".equals(bundle.getRequiredManifestAssetKeysJson())
        || bundle.getManifestHash() == null
        || !bundle.getManifestHash().matches("sha256:[0-9a-f]{64}")) {
      throw new IllegalStateException(
          "Isolated publication fixture requires the exact empty asset candidate for its Version");
    }
    version.setVersionState(VersionLifecycleState.PUBLISHED);
    version.setVersionStateEpoch(Math.addExact(version.getVersionStateEpoch(), 1));
    versions.save(version);
    var artifact = new VersionAssetArtifact();
    artifact.setTenantId(operation.tenantKey());
    artifact.setVersionId(operation.versionId());
    artifact.setArtifactState(VersionAssetArtifactState.PUBLISHED);
    artifact.setStateEpoch(1);
    artifact.setExportedVersionNumber(version.getVersionNumber());
    artifact.setManifestHash(bundle.getManifestHash());
    artifact.setLastWorkflowId(operation.workflowId());
    artifact.setManifestSchemaVersion(bundle.getManifestSchemaVersion());
    artifact.setArtifactDigestsJson(bundle.getArtifactDigestsJson());
    artifact.setExportedManifestAssetKeysJson(bundle.getRequiredManifestAssetKeysJson());
    String manifestDigest = bundle.getManifestHash();
    artifact.setPublishedObjectProofsJson(
        "[{\"immutableObjectKey\":\"manifests/sha256/"
            + manifestDigest.substring("sha256:".length())
            + "\",\"contentDigest\":\""
            + manifestDigest
            + "\"}]");
    artifact.setCandidateSnapshotVersionId(snapshot.versionId());
    artifact.setCandidatePublicBaseUrl("https://assets.example.invalid/assets");
    new VersionAssetArtifactRepository(dsl).save(artifact);
    attempt.setStatus(PublishAttemptStatus.SUCCEEDED);
    attempts.save(attempt);
    attempts.sealPublication(attempt, true);
    return bundle;
  }
}
