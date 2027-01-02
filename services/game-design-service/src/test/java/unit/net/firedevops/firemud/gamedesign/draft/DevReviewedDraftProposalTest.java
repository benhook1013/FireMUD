package net.firedevops.firemud.gamedesign.draft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.WorldManifest;
import net.firedevops.firemud.common.testing.DevInitialDraftReceiptFixture;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.gamedesign.publication.TemplateConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

class DevReviewedDraftProposalTest {
  @Test
  void rebuildsIdenticalBytesForOneOperationAndNewIdentitiesForAnother() throws Exception {
    var initial = DevInitialDraftReceiptFixture.create();
    var base = base(initial);
    var content = WorldContentFixture.twoRooms();
    var request = new ProposalRequest(UUID.randomUUID(), initial, content);

    var proposal = DevReviewedDraftProposal.build(request, base);

    assertThat(DevReviewedDraftProposal.build(request, base).canonicalBytes())
        .isEqualTo(proposal.canonicalBytes());
    var other =
        DevReviewedDraftProposal.build(
            new ProposalRequest(UUID.randomUUID(), initial, content), base);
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
    assertThat(proposal.world()).contains(content.manifest());
    var policy =
        new ObjectMapper().readTree(proposal.revisions().getFirst().payload()).get("policy");
    assertThat(policy.get("worldSlug").asString()).isEqualTo(initial.source().worldSlug());
    assertThat(policy.get("entryPolicy").asString()).isEqualTo("PRESEEDED_ONLY");
    assertThat(policy.get("stateScope").asString()).isEqualTo("SHARED");
  }

  @Test
  void aFullWorldTravelsOnlyByPartAndTheHeaderBindsThemAll() {
    var initial = DevInitialDraftReceiptFixture.create();
    var content = WorldContentFixture.regional(2000);
    var request = new ProposalRequest(UUID.randomUUID(), initial, content);
    var proposal = DevReviewedDraftProposal.build(request, base(initial));
    assertThat(proposal.canonicalJson()).doesNotContain("Meadows", "r-1999");
    assertThat(proposal.affectedUnits(Owner.WORLD_MANAGEMENT)).hasSize(6);
    var response = DevReviewedDraftGrpcCodec.toResponse(request, proposal);
    assertThat(DevReviewedDraftGrpcCodec.fromResponse(request, response)).isEqualTo(proposal);
    WorldManifest.split(
        content,
        (part, bytes) -> {
          var wire = DevReviewedDraftGrpcCodec.stage(proposal, part.digest(), bytes);
          assertThat(wire.getSerializedSize())
              .isLessThanOrEqualTo(DevReviewedDraftGrpcCodec.MAX_PART_WIRE_BYTES);
          var forwarded = DevReviewedDraftGrpcCodec.toWorldRequest(wire);
          assertThat(forwarded.toByteString()).isEqualTo(wire.toByteString());
          var upload = DevReviewedDraftGrpcCodec.stagedBinding(forwarded);
          assertThat(upload.commitId()).isEqualTo(proposal.commitId());
          assertThat(upload.bindingDigest()).isEqualTo(proposal.digest());
          if (part.equals(content.manifest().parts().getFirst())) {
            assertThat(upload.header()).contains(proposal);
          } else {
            assertThat(upload.header()).isEmpty();
            assertThat(wire.getSerializedSize() - bytes.length).isLessThanOrEqualTo(512);
          }
        });
    System.out.printf("WORLD_HEADER reviewed=%d%n", proposal.canonicalBytes().length);
  }

  /** The header still fits independently of the room text. */
  @ParameterizedTest
  @CsvSource({"10,x", "3,x", "8,\\\"", "8,\\n", "8,\u00e9"})
  void theLargestAcceptedWorldFitsInOneProposal(int rooms, String text) {
    var initial = DevInitialDraftReceiptFixture.create();
    var request =
        new ProposalRequest(UUID.randomUUID(), initial, WorldContentFixture.largest(rooms, text));

    var proposal = DevReviewedDraftProposal.build(request, base(initial));

    assertThat(proposal.canonicalBytes().length)
        .isLessThanOrEqualTo(DevReviewedDraftGrpcCodec.MAX_REVIEW_BYTES);
    var response = DevReviewedDraftGrpcCodec.toResponse(request, proposal);
    assertThat(DevReviewedDraftGrpcCodec.fromResponse(request, response)).isEqualTo(proposal);
  }

  private static GameDesignReviewedBaseEvidence base(DevInitialDraftCreationReceipt initial) {
    var base = mock(GameDesignReviewedBaseEvidence.class);
    when(base.target()).thenReturn(initial.target());
    when(base.reference())
        .thenReturn(
            new DraftBaseReference(DraftBaseReference.Kind.GENESIS, initial.genesisReceiptId()));
    return base;
  }
}
