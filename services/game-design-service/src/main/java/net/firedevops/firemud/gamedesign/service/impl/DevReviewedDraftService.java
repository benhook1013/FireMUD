package net.firedevops.firemud.gamedesign.service.impl;

import java.util.Objects;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.CommitRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.PublishRequest;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.gamedesign.draft.DevReviewedDraftProposal;
import net.firedevops.firemud.gamedesign.draft.DraftCommitCoordinatorRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignDraftTerminalOutcome;
import net.firedevops.firemud.gamedesign.draft.GameDesignReviewedBaseEvidence;
import net.firedevops.firemud.gamedesign.draft.GameDesignReviewedBaseRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignWorldSourceCommitService;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.publication.TemplateReferenceRepository;
import net.firedevops.firemud.gamedesign.v1.StageWorldPartRequest;
import net.firedevops.firemud.gamedesign.v1.StageWorldPartResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Proposes, commits and publishes one playable-dev World from its content file. Game Design is the
 * only source of the proposal: a commit rebuilds it from the content it carries and current owner
 * evidence and refuses anything different, so nothing beside that content can be introduced.
 */
final class DevReviewedDraftService {
  private final DevInitialDraftCreationService drafts;
  private final WorldAuthoredVersionIdentityClient worldVersion;
  private final GameDesignSourceRepository sources;
  private final GameDesignReviewedBaseRepository reviewedBases;
  private final DraftCommitCoordinatorRepository coordinator;
  private final GameDesignWorldSourceCommitService commits;
  private final TemplateReferenceRepository templateReferences;
  private final OrdinaryDevOneShotPublication publication;
  private final TransactionTemplate write;

  DevReviewedDraftService(
      boolean enabled,
      String namespace,
      DevInitialDraftCreationService drafts,
      WorldAuthoredVersionIdentityClient worldVersion,
      GameDesignSourceRepository sources,
      GameDesignReviewedBaseRepository reviewedBases,
      DraftCommitCoordinatorRepository coordinator,
      GameDesignWorldSourceCommitService commits,
      TemplateReferenceRepository templateReferences,
      OrdinaryDevOneShotPublication publication,
      PlatformTransactionManager transactions) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) {
      throw new IllegalArgumentException("Explicit playable-dev reviewed Draft owner required");
    }
    this.drafts = Objects.requireNonNull(drafts);
    this.worldVersion = Objects.requireNonNull(worldVersion);
    this.sources = Objects.requireNonNull(sources);
    this.reviewedBases = Objects.requireNonNull(reviewedBases);
    this.coordinator = Objects.requireNonNull(coordinator);
    this.commits = Objects.requireNonNull(commits);
    this.templateReferences = Objects.requireNonNull(templateReferences);
    this.publication = Objects.requireNonNull(publication);
    write = new TransactionTemplate(Objects.requireNonNull(transactions));
    write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    write.setTimeout(15);
  }

  StageWorldPartResponse stage(StageWorldPartRequest request) {
    outsideSql();
    var wire = DevReviewedDraftGrpcCodec.toWorldRequest(request);
    var upload = DevReviewedDraftGrpcCodec.stagedBinding(wire);
    var binding = upload.header();
    if (binding.isPresent() && ownsPart(binding.orElseThrow(), wire.getDigest())) {
      write.executeWithoutResult(ignored ->
          coordinator.stagePart(
              binding.orElseThrow(), wire.getDigest(), wire.getCanonicalPart().toByteArray()));
    } else {
      commits.stage(wire, upload);
    }
    return DevReviewedDraftGrpcCodec.proposalReceipt(upload.commitId(), wire.getDigest());
  }

  private static boolean ownsPart(DraftCommitBinding binding, String digest) {
    var world = binding.world().orElseThrow();
    return digest.equals(world.topicsDigest()) || digest.equals(world.thingsDigest());
  }

  /** Locks and reads the exact current Draft; retains nothing. */
  DraftCommitBinding propose(ProposalRequest request) {
    outsideSql();
    requireDeliveredInitial(request.initial());
    return Objects.requireNonNull(write.execute(ignored -> propose(request, currentBase(request))));
  }

  /**
   * Commits the exact proposal inside Account's original operation. A retained outcome is returned
   * without using the creator credential again.
   */
  void commit(CommitRequest request, String creatorCredential) {
    outsideSql();
    if (commits.readOriginalTerminal(request.original()).isPresent()) return;
    requireDeliveredInitial(request.initial());
    var binding = request.reviewed();
    write.executeWithoutResult(ignored -> {
      coordinator.lockVersion(binding.target());
      // A claimed proposal was checked when it was first retained; never re-resolve its base.
      if (reviewedBases.read(binding).isPresent()) return;
      var content =
          binding
              .world()
              .orElseThrow(() -> new IllegalArgumentException("Authored world content required"));
      var proposal = new ProposalRequest(request.operationId(), request.initial(), content);
      var base = currentBase(proposal);
      if (!propose(proposal, base).equals(binding)) {
        throw new IllegalArgumentException("Commit differs from the exact reviewed proposal");
      }
      coordinator.readTopics(binding);
      coordinator.readThings(binding);
      sources.claimReviewed(binding, base);
    });
    commits.commit(request.original(), creatorCredential);
  }

  /** Publishes only what this exact operation committed; a commit alone never reaches here. */
  void publish(PublishRequest request, String creatorCredential) {
    outsideSql();
    if (commits
        .readOriginalTerminal(request.committed().original())
        .filter(terminal -> terminal.result() == GameDesignDraftTerminalOutcome.Result.COMMITTED)
        .isEmpty()) {
      throw new IllegalStateException("Committed reviewed Draft unavailable");
    }
    // The commit is this new tenant's complete template inventory, and launch reads only an
    // enforced one. Repeating a publish leaves an enforced tenant as it is.
    write.executeWithoutResult(ignored ->
        templateReferences.validateAndEnforce(
            request.committed().initial().target().canonicalTenantId()));
    publication.publish(request, creatorCredential);
  }

  private DraftCommitBinding propose(ProposalRequest request, GameDesignReviewedBaseEvidence base) {
    var proposal = DevReviewedDraftProposal.build(request, base);
    // Refuse a second, different operation here, before Account reserves anything for it.
    if (coordinator
            .readApplicationSlot(proposal.target())
            .filter(slot -> !slot.commitId().equals(proposal.commitId()))
            .isPresent()
        || coordinator
            .readVisibilityFence(proposal.target())
            .filter(fence -> !fence.commitId().equals(proposal.commitId()))
            .isPresent()) {
      throw new IllegalStateException("Another reviewed Draft already owns this Version");
    }
    sources.validateInput(proposal);
    return proposal;
  }

  private GameDesignReviewedBaseEvidence currentBase(ProposalRequest request) {
    var target = request.initial().target();
    var genesis =
        sources
            .readGenesis(target)
            .orElseThrow(() -> new IllegalStateException("Initial Draft genesis unavailable"));
    return reviewedBases.resolve(
        target,
        new DraftBaseReference(DraftBaseReference.Kind.GENESIS, genesis.policy().receiptId()));
  }

  /**
   * World must already hold this exact source and Version. Checking first means an undelivered
   * source refuses cleanly instead of leaving Account and Game Design holding a partial commit.
   */
  private void requireDeliveredInitial(DevInitialDraftCreationReceipt initial) {
    OrdinaryDevAuthoredSourceDeliveryFactory.requireExactOriginal(
        initial,
        drafts
            .readCommitted(initial.request())
            .orElseThrow(() -> new IllegalStateException("Committed initial Draft unavailable")));
    DevInitialDraftSourceDeliveryGrpcCodec.requireRetainedAssociation(
        initial,
        worldVersion.associate(
            DevInitialDraftSourceDeliveryGrpcCodec.associationRequest(initial).asRetainedOnly()));
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Reviewed Draft phase requires no ambient transaction");
    }
  }
}
