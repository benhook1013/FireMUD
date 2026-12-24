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
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Account's side of the reviewed Draft commit. Account reserves the exact original operation before
 * dispatch and decides the outcome only from Game Design's and World's durable results, never from
 * the reply. The reserved operation is the only retained state, so a repeated operator call with
 * the same operation ID always continues the same commit.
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

  private final AccountControlUiActorService actors;
  private final AccountHostedTermsService terms;
  private final AccountDevReviewedDraftClient gameDesign;
  private final AccountDraftTerminalReconciliationService reconciliation;

  AccountDevReviewedDraftPhase(
      boolean enabled,
      String namespace,
      AccountControlUiActorService actors,
      AccountHostedTermsService terms,
      AccountDevReviewedDraftClient gameDesign,
      AccountDraftTerminalReconciliationService reconciliation) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) throw unavailable();
    this.actors = Objects.requireNonNull(actors);
    this.terms = Objects.requireNonNull(terms);
    this.gameDesign = Objects.requireNonNull(gameDesign);
    this.reconciliation = Objects.requireNonNull(reconciliation);
  }

  /** The caller has already authenticated the creator and re-read this settled initial Draft. */
  DraftCommitBinding prepare(DevInitialDraftCreationReceipt initial, UUID commitOperationId) {
    var request = new ProposalRequest(commitOperationId, initial);
    return retained(request)
        .map(CommitRequest::reviewed)
        .orElseGet(() -> gameDesign.propose(request));
  }

  Result commit(
      String creatorJwt,
      DevInitialDraftCreationReceipt initial,
      UUID commitOperationId,
      String reviewedDigest) {
    var proposal = new ProposalRequest(commitOperationId, initial);
    var retained = retained(proposal);
    var reviewed =
        retained.map(CommitRequest::reviewed).orElseGet(() -> gameDesign.propose(proposal));
    if (!reviewed.digest().equals(reviewedDigest)) throw unavailable();
    if (retained.isPresent()) {
      // The first reply may only have been lost, so read the owners before dispatching again.
      var settled = settle(retained.orElseThrow());
      if (settled.outcome() != Outcome.UNRESOLVED) return settled;
    }
    var original =
        retained.orElseGet(() ->
            new CommitRequest(
                initial,
                actors.reserveOriginalDraft(
                    creatorJwt,
                    commitOperationId,
                    reviewed,
                    terms.captureCurrentEnvironmentBoundary())));
    try {
      gameDesign.commit(original, creatorJwt);
    } catch (StatusRuntimeException unknown) {
      LOG.warn(
          "Reviewed Draft commit {} has an unknown reply ({}); reading owner results",
          commitOperationId,
          unknown.getStatus().getCode());
    }
    return settle(original);
  }

  private Optional<CommitRequest> retained(ProposalRequest request) {
    return actors
        .readRetainedOriginalDraft(request.commitOperationId())
        .map(original -> new CommitRequest(request.initial(), original));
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

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact reviewed Draft phase unavailable");
  }
}
