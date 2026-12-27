package net.firedevops.firemud.accountservice.service.session;

import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftTerminalReconciliationService;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository.Settlement;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.CommitRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.PublishRequest;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.WorldContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Account's side of the reviewed Draft commit and its separate publication. Account reserves the
 * exact original operation before dispatch and decides the outcome only from Game Design's and
 * World's durable results, never from the reply. The reserved operation is the only retained state,
 * so a repeated operator call with the same operation ID always continues the same commit. A
 * publication likewise has one outcome: the settlement Account recorded after reading both owners'
 * terminals.
 */
final class AccountDevReviewedDraftPhase {
  private static final Logger LOG = LoggerFactory.getLogger(AccountDevReviewedDraftPhase.class);

  enum Outcome {
    COMMITTED,
    ABORTED,
    /** Still held. Repeat the same operation; never start another one. */
    UNRESOLVED
  }

  record Result(UUID commitOperationId, UUID commitId, Outcome outcome) {}

  enum PublishOutcome {
    PUBLISHED,
    ABORTED,
    /** Still open. Repeat the same operation; never start another one. */
    UNRESOLVED
  }

  record PublishResult(UUID publishOperationId, String publishRequestId, PublishOutcome outcome) {}

  private final AccountControlUiActorService actors;
  private final AccountHostedTermsService terms;
  private final AccountDevReviewedDraftClient gameDesign;
  private final AccountDraftTerminalReconciliationService reconciliation;
  private final AccountPublicationAuthorizationRepository publications;

  AccountDevReviewedDraftPhase(
      boolean enabled,
      String namespace,
      AccountControlUiActorService actors,
      AccountHostedTermsService terms,
      AccountDevReviewedDraftClient gameDesign,
      AccountDraftTerminalReconciliationService reconciliation,
      AccountPublicationAuthorizationRepository publications) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) throw unavailable();
    this.actors = Objects.requireNonNull(actors);
    this.terms = Objects.requireNonNull(terms);
    this.gameDesign = Objects.requireNonNull(gameDesign);
    this.reconciliation = Objects.requireNonNull(reconciliation);
    this.publications = Objects.requireNonNull(publications);
  }

  /** The caller has already authenticated the creator and re-read this settled initial Draft. */
  DraftCommitBinding prepare(
      DevInitialDraftCreationReceipt initial, UUID commitOperationId, WorldContent content) {
    var request = new ProposalRequest(commitOperationId, initial, content);
    var reviewed =
        retained(commitOperationId, initial)
            .map(CommitRequest::reviewed)
            .orElseGet(() -> gameDesign.propose(request));
    requireContent(reviewed, content);
    return reviewed;
  }

  Result commit(
      String creatorJwt,
      DevInitialDraftCreationReceipt initial,
      UUID commitOperationId,
      WorldContent content,
      String reviewedDigest) {
    var proposal = new ProposalRequest(commitOperationId, initial, content);
    var retained = retained(commitOperationId, initial);
    var reviewed =
        retained.map(CommitRequest::reviewed).orElseGet(() -> gameDesign.propose(proposal));
    requireContent(reviewed, content);
    if (!reviewed.digest().equals(reviewedDigest)) throw unavailable();
    if (retained.isPresent()) {
      // The first reply may only have been lost, so read the owners before dispatching again.
      var settled = settle(retained.orElseThrow());
      if (settled.outcome() != Outcome.UNRESOLVED) return settled;
    }
    var original =
        retained.orElseGet(() ->
            actors.reserveReviewedDraft(
                creatorJwt, proposal, reviewed, terms.captureCurrentEnvironmentBoundary()));
    try {
      gameDesign.stage(reviewed, content);
      gameDesign.commit(original, creatorJwt);
    } catch (StatusRuntimeException unknown) {
      LOG.warn(
          "Reviewed Draft commit {} has an unknown reply ({}); reading owner results",
          commitOperationId,
          unknown.getStatus().getCode());
    }
    return settle(original);
  }

  /** Publishes a committed Draft only on this separate request; committing never leads here. */
  PublishResult publish(
      String creatorJwt,
      DevInitialDraftCreationReceipt initial,
      UUID commitOperationId,
      UUID publishOperationId) {
    var committed =
        retained(commitOperationId, initial).orElseThrow(AccountDevReviewedDraftPhase::unavailable);
    if (settle(committed).outcome() != Outcome.COMMITTED) throw unavailable();
    var request = new PublishRequest(publishOperationId, committed);
    var prior = outcome(request);
    if (prior.outcome() != PublishOutcome.UNRESOLVED) return prior;
    try {
      gameDesign.publish(request, creatorJwt);
    } catch (StatusRuntimeException unknown) {
      LOG.warn(
          "Reviewed Draft publication {} has an unknown reply ({}); reading its settlement",
          publishOperationId,
          unknown.getStatus().getCode());
    }
    return outcome(request);
  }

  private PublishResult outcome(PublishRequest request) {
    return new PublishResult(
        request.publishOperationId(),
        request.publishRequestId(),
        publications
            .readSettledWorldOutcome(request.committed().reviewed(), request.publishRequestId())
            .map(PublishOutcome::valueOf)
            .orElse(PublishOutcome.UNRESOLVED));
  }

  private Optional<CommitRequest> retained(
      UUID commitOperationId, DevInitialDraftCreationReceipt initial) {
    return actors
        .readRetainedOriginalDraft(commitOperationId)
        .map(original -> new CommitRequest(initial, original));
  }

  private Result settle(CommitRequest original) {
    Settlement settlement;
    try {
      settlement = reconciliation.reconcile(original.operationId()).orElse(Settlement.PENDING);
    } catch (StatusRuntimeException unread) {
      LOG.warn(
          "Reviewed Draft commit {} owner result is not readable yet ({})",
          original.operationId(),
          unread.getStatus().getCode());
      settlement = Settlement.PENDING;
    }
    return new Result(
        original.operationId(),
        original.original().commitId(),
        switch (settlement) {
          case COMMITTED -> Outcome.COMMITTED;
          case FAILED_NONPUBLICATION -> Outcome.ABORTED;
          case PENDING -> Outcome.UNRESOLVED;
        });
  }

  private static void requireContent(DraftCommitBinding binding, WorldContent content) {
    if (binding.world().filter(content.manifest()::equals).isEmpty()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact reviewed Draft phase unavailable");
  }
}
