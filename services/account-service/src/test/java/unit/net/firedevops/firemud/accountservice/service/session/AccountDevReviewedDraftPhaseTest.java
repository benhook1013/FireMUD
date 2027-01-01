package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftTerminalReconciliationService;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository.Settlement;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.service.session.AccountDevReviewedDraftPhase.Outcome;
import net.firedevops.firemud.accountservice.service.session.AccountDevReviewedDraftPhase.PublishOutcome;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.CommitRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.PublishRequest;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceKind;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.testing.DevInitialDraftReceiptFixture;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import org.junit.jupiter.api.Test;

class AccountDevReviewedDraftPhaseTest {
  private static final String CREATOR = "creator";
  private final AccountControlUiActorService actors = mock(AccountControlUiActorService.class);
  private final AccountDevReviewedDraftClient gameDesign =
      mock(AccountDevReviewedDraftClient.class);
  private final AccountDraftTerminalReconciliationService owners =
      mock(AccountDraftTerminalReconciliationService.class);
  private final AccountPublicationAuthorizationRepository publications =
      mock(AccountPublicationAuthorizationRepository.class);
  private final AccountDevReviewedDraftPhase phase = phase(true, "playable-dev");
  private final DevInitialDraftCreationReceipt initial = DevInitialDraftReceiptFixture.create();
  private final UUID operation = UUID.randomUUID();
  private final WorldContent content = WorldContentFixture.twoRooms();
  private final ProposalRequest proposal = new ProposalRequest(operation, initial, content);
  private final DraftCommitBinding reviewed =
      DraftCommitBinding.create(
          initial.target(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          "genesis:" + initial.genesisReceiptId(),
          List.of(
              new RevisionPayload(
                  "0", UUID.randomUUID(), DraftCommitBinding.Owner.WORLD_MANAGEMENT, "{}")),
          List.of(
              new AffectedUnit(
                  DraftCommitBinding.Owner.WORLD_MANAGEMENT,
                  "REGION",
                  "region",
                  "AGGREGATE",
                  "region",
                  "0")),
          content.manifest());
  private final CommitRequest original = original();

  @Test
  void existsOnlyInTheEnabledPlayableDevInstallation() {
    assertThatThrownBy(() -> phase(false, "playable-dev")).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> phase(true, "prod")).isInstanceOf(RuntimeException.class);
  }

  @Test
  void aChangedReviewReservesAndSendsNothing() {
    when(actors.readRetainedOriginalDraft(operation)).thenReturn(Optional.empty());
    when(gameDesign.propose(proposal)).thenReturn(reviewed);

    assertThatThrownBy(
            () -> phase.commit(CREATOR, initial, operation, content, "sha256:" + "b".repeat(64)))
        .isInstanceOf(IllegalStateException.class);

    verify(actors, never()).reserveReviewedDraft(any(), any(), any(), any());
    verify(gameDesign, never()).commit(any(), any());
    verifyNoInteractions(owners);
  }

  @Test
  void anUnknownReplyIsDecidedOnlyByTheOwnersResults() {
    when(actors.readRetainedOriginalDraft(operation)).thenReturn(Optional.empty());
    when(gameDesign.propose(proposal)).thenReturn(reviewed);
    when(actors.reserveReviewedDraft(eq(CREATOR), eq(proposal), eq(reviewed), any()))
        .thenReturn(original);
    org.mockito.Mockito.doThrow(Status.UNAVAILABLE.asRuntimeException())
        .when(gameDesign)
        .commit(original, CREATOR);
    when(owners.reconcile(operation))
        .thenThrow(Status.UNAVAILABLE.asRuntimeException())
        .thenReturn(Optional.of(Settlement.PENDING))
        .thenReturn(Optional.of(Settlement.FAILED_NONPUBLICATION))
        .thenReturn(Optional.of(Settlement.COMMITTED));

    for (var expected :
        List.of(Outcome.UNRESOLVED, Outcome.UNRESOLVED, Outcome.ABORTED, Outcome.COMMITTED)) {
      var result = phase.commit(CREATOR, initial, operation, content, reviewed.digest());
      assertThat(result.outcome()).isEqualTo(expected);
      assertThat(result.commitId()).isEqualTo(reviewed.commitId());
    }
  }

  @Test
  void aFailedUploadSendsNoCommitAndIsResumedWithTheSameOriginalUntilSettled() {
    when(actors.readRetainedOriginalDraft(operation))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(original.original()));
    when(gameDesign.propose(proposal)).thenReturn(reviewed);
    when(actors.reserveReviewedDraft(eq(CREATOR), eq(proposal), eq(reviewed), any()))
        .thenReturn(original);
    org.mockito.Mockito.doThrow(Status.UNAVAILABLE.asRuntimeException())
        .doNothing()
        .when(gameDesign)
        .stage(reviewed, content);
    when(owners.reconcile(operation)).thenReturn(Optional.of(Settlement.PENDING));

    assertThat(phase.commit(CREATOR, initial, operation, content, reviewed.digest()).outcome())
        .isEqualTo(Outcome.UNRESOLVED);
    verify(gameDesign, never()).commit(any(), any());
    verify(owners).reconcile(operation);

    phase.commit(CREATOR, initial, operation, content, reviewed.digest());
    verify(gameDesign).commit(original, CREATOR);

    when(owners.reconcile(operation)).thenReturn(Optional.of(Settlement.COMMITTED));
    assertThat(phase.commit(CREATOR, initial, operation, content, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);
    verify(gameDesign, times(2)).stage(reviewed, content);
    verify(actors).reserveReviewedDraft(any(), any(), any(), any());
  }

  @Test
  void aRetainedDigestCannotAuthorizeOtherContentOrEvenReadItsOutcome() {
    when(actors.readRetainedOriginalDraft(operation)).thenReturn(Optional.of(original.original()));
    var changed = WorldContent.parse(content.canonicalJson().replace("Test Hall", "Lobby"));

    assertThatThrownBy(() -> phase.prepare(initial, operation, changed))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> phase.commit(CREATOR, initial, operation, changed, reviewed.digest()))
        .isInstanceOf(IllegalStateException.class);

    verify(actors, never()).reserveReviewedDraft(any(), any(), any(), any());
    verifyNoInteractions(owners, gameDesign);
  }

  @Test
  void aRetainedOperationIsReadBackAndNeverProposedReservedOrResentOnceSettled() {
    when(actors.readRetainedOriginalDraft(operation)).thenReturn(Optional.of(original.original()));
    when(owners.reconcile(operation)).thenReturn(Optional.of(Settlement.COMMITTED));

    assertThat(phase.prepare(initial, operation, content)).isEqualTo(reviewed);
    assertThat(phase.commit(CREATOR, initial, operation, content, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);

    verify(actors, never()).reserveReviewedDraft(any(), any(), any(), any());
    verifyNoInteractions(gameDesign);
  }

  @Test
  void publishesNothingUntilTheDraftHasCommitted() {
    var publish = UUID.randomUUID();
    when(actors.readRetainedOriginalDraft(operation))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(original.original()));
    when(owners.reconcile(operation))
        .thenReturn(Optional.of(Settlement.PENDING))
        .thenReturn(Optional.of(Settlement.FAILED_NONPUBLICATION));

    for (int attempt = 0; attempt < 3; attempt++) {
      assertThatThrownBy(() -> phase.publish(CREATOR, initial, operation, publish))
          .isInstanceOf(IllegalStateException.class);
    }

    verifyNoInteractions(gameDesign, publications);
  }

  @Test
  void aPublicationIsDecidedOnlyByAccountsSettlementAndNeverResentOnceSettled() {
    var publish = new PublishRequest(UUID.randomUUID(), original);
    when(actors.readRetainedOriginalDraft(operation)).thenReturn(Optional.of(original.original()));
    when(owners.reconcile(operation)).thenReturn(Optional.of(Settlement.COMMITTED));
    // First call: a lost reply with nothing settled. Second: a good reply, still not settled.
    org.mockito.Mockito.doThrow(Status.UNAVAILABLE.asRuntimeException())
        .doNothing()
        .when(gameDesign)
        .publish(publish, CREATOR);
    when(publications.readSettledWorldOutcome(reviewed, publish.publishRequestId()))
        .thenReturn(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty())
        .thenReturn(Optional.of("PUBLISHED"));

    for (var expected :
        List.of(PublishOutcome.UNRESOLVED, PublishOutcome.UNRESOLVED, PublishOutcome.PUBLISHED)) {
      var result = phase.publish(CREATOR, initial, operation, publish.publishOperationId());
      assertThat(result.outcome()).isEqualTo(expected);
      assertThat(result.publishRequestId()).isEqualTo(publish.publishRequestId());
    }

    verify(gameDesign, times(2)).publish(publish, CREATOR);
  }

  private AccountDevReviewedDraftPhase phase(boolean enabled, String namespace) {
    return new AccountDevReviewedDraftPhase(
        enabled,
        namespace,
        actors,
        mock(AccountHostedTermsService.class),
        gameDesign,
        owners,
        publications);
  }

  private CommitRequest original() {
    var actor = initial.request().action().actorAccountId();
    return new CommitRequest(
        initial,
        new DraftAuthorizationFenceBinding(
                operation,
                reviewed.requestId(),
                reviewed.commitId(),
                UUID.randomUUID(),
                actor,
                initial.target().canonicalTenantId(),
                initial.target().canonicalVersionId(),
                reviewed.baseCommitId(),
                "0",
                reviewed.canonicalBytes(),
                reviewed.canonicalBytes(),
                reviewed.digest(),
                List.of(
                    new SourceEvidence(
                        SourceKind.GLOBAL_ROLES,
                        actor.toString(),
                        null,
                        "1",
                        null,
                        null,
                        new byte[] {1})))
            .withRequiredOwners());
  }
}
