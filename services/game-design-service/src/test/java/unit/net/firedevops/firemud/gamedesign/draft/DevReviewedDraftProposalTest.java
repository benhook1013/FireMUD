package net.firedevops.firemud.gamedesign.draft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.testing.DevInitialDraftReceiptFixture;
import net.firedevops.firemud.gamedesign.publication.TemplateConfigSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class DevReviewedDraftProposalTest {
  @Test
  void rebuildsIdenticalBytesForOneOperationAndNewIdentitiesForAnother() throws Exception {
    var initial = DevInitialDraftReceiptFixture.create();
    var base = mock(GameDesignReviewedBaseEvidence.class);
    when(base.target()).thenReturn(initial.target());
    when(base.reference())
        .thenReturn(
            new DraftBaseReference(DraftBaseReference.Kind.GENESIS, initial.genesisReceiptId()));
    var request = new ProposalRequest(UUID.randomUUID(), initial);

    var proposal = DevReviewedDraftProposal.build(request, base);

    assertThat(DevReviewedDraftProposal.build(request, base).canonicalBytes())
        .isEqualTo(proposal.canonicalBytes());
    var other =
        DevReviewedDraftProposal.build(new ProposalRequest(UUID.randomUUID(), initial), base);
    assertThat(other.requestId()).isNotEqualTo(proposal.requestId());
    assertThat(other.commitId()).isNotEqualTo(proposal.commitId());
    assertThat(proposal.target()).isEqualTo(initial.target());
    assertThat(proposal.baseCommitId()).isEqualTo("genesis:" + initial.genesisReceiptId());

    assertThat(proposal.revisions())
        .extracting(revision -> revision.owner())
        .containsExactly(
            Owner.GAME_DESIGN_CONTROL_PLANE,
            Owner.GAME_DESIGN_CONTROL_PLANE,
            Owner.GAME_DESIGN_CONTROL_PLANE,
            Owner.GAME_DESIGN_CONTROL_PLANE,
            Owner.WORLD_MANAGEMENT,
            Owner.WORLD_MANAGEMENT,
            Owner.WORLD_MANAGEMENT,
            Owner.WORLD_MANAGEMENT,
            Owner.WORLD_MANAGEMENT,
            Owner.WORLD_MANAGEMENT);
    assertThat(proposal.revisions())
        .extracting(revision -> revision.revisionId())
        .doesNotHaveDuplicates();
    assertThat(TemplateConfigSource.mutations(proposal))
        .filteredOn(TemplateConfigSource.Mutation::changesTemplateRow)
        .singleElement()
        .satisfies(template -> {
          assertThat(template.operation()).isEqualTo(TemplateConfigSource.OperationKind.CREATE);
          template.config().requireAvailableOwnerReads();
        });
    var policy =
        new ObjectMapper().readTree(proposal.revisions().getFirst().payload()).get("policy");
    assertThat(policy.get("worldSlug").asString()).isEqualTo(initial.source().worldSlug());
    assertThat(policy.get("entryPolicy").asString()).isEqualTo("PRESEEDED_ONLY");
    assertThat(policy.get("stateScope").asString()).isEqualTo("SHARED");
  }
}
