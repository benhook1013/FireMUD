package net.firedevops.firemud.gamedesign.draft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.util.JsonFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.gamedesign.v1.WorldDesignMutationRevision;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import org.junit.jupiter.api.Test;

/** Pure proposal shape; controlled checked-base carrier only, no claim of applied owner state. */
class PlayableDevTwoRoomWorldInputTest {
  private final UUID tenant = UUID.randomUUID();
  private final UUID version = UUID.randomUUID();
  private final UUID commit = UUID.randomUUID();
  private final TargetProof target =
      new TargetProof(
          tenant, version, 7L, tenant.toString(), 1L, tenant.toString(), "NEW_GAME_ROW");
  private final GameDesignReviewedBaseEvidence base = mock(GameDesignReviewedBaseEvidence.class);
  private final PlayableDevTwoRoomWorldInput.InputIds ids =
      new PlayableDevTwoRoomWorldInput.InputIds(
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          List.of(
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID()));

  @Test
  void declaresTwoRoomsReciprocalExitsExactStartAndNoEntityOrAutomationPopulation()
      throws Exception {
    when(base.target()).thenReturn(target);
    when(base.reference())
        .thenReturn(new DraftBaseReference(DraftBaseReference.Kind.GENESIS, UUID.randomUUID()));
    var input = PlayableDevTwoRoomWorldInput.build("playable-dev", target, base, commit, 3, ids);
    assertThat(input)
        .isEqualTo(
            PlayableDevTwoRoomWorldInput.build("playable-dev", target, base, commit, 3, ids));
    assertThat(input.revisions()).hasSize(6);
    assertThat(input.affectedUnits()).hasSize(12).doesNotHaveDuplicates();
    var mutations = new ArrayList<WorldDesignMutationRevision>();
    for (int i = 0; i < input.revisions().size(); i++) {
      var revision = input.revisions().get(i);
      assertThat(revision.revisionOrder()).isEqualTo(Integer.toString(i + 3));
      assertThat(revision.revisionId()).isEqualTo(ids.logicalRevisions().get(i));
      assertThat(revision.owner()).isEqualTo(Owner.WORLD_MANAGEMENT);
      var decoded = WorldDesignMutationRevision.newBuilder();
      JsonFormat.parser().merge(revision.payload(), decoded);
      var value = decoded.build();
      assertThat(value.getCommitId()).isEqualTo(commit.toString());
      assertThat(value.getScopeId()).isEqualTo(ids.region().toString());
      assertThat(value.getExpectedDraftRevisionEpoch()).isZero();
      assertThat(value.getExpectedDraftScopeRevisionEpoch()).isZero();
      assertThat(
              input.affectedUnits().stream()
                  .filter(unit -> unit.aggregateId().equals(value.getAggregateId()))
                  .toList())
          .hasSize(2)
          .allMatch(unit -> unit.expectedEpoch().equals("0"));
      mutations.add(value);
    }
    assertThat(mutations.stream().filter(WorldDesignMutationRevision::hasFreshGraphDeclaration))
        .hasSize(1);
    var declaration = mutations.getFirst().getFreshGraphDeclaration();
    assertThat(declaration.getStartLocation().getRoomTemplateId())
        .isEqualTo(ids.startRoom().toString());
    assertThat(declaration.getFamilyCountsList()).hasSize(6);
    assertThat(
            declaration.getFamilyCountsList().stream()
                .filter(
                    f -> f.getFamily() == WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM)
                .findFirst()
                .orElseThrow()
                .getCount())
        .isEqualTo(2);
    assertThat(
            declaration.getFamilyCountsList().stream()
                .filter(f ->
                    f.getFamily() == WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT)
                .findFirst()
                .orElseThrow()
                .getCount())
        .isEqualTo(2);
    assertThat(declaration.getInboundSourceClosure().getFamilyCountsList())
        .hasSize(7)
        .allMatch(f -> f.getCount() == 0);
    assertThat(mutations.stream().filter(WorldDesignMutationRevision::hasGenerationRule)).isEmpty();
    assertThat(mutations.stream().filter(WorldDesignMutationRevision::hasWorldEntitySpawnBinding))
        .isEmpty();
    var east = mutations.get(4).getRoomExit();
    var west = mutations.get(5).getRoomExit();
    assertThat(east.getFromRoomId()).isEqualTo(ids.startRoom().toString());
    assertThat(east.getToRoomId()).isEqualTo(ids.eastRoom().toString());
    assertThat(east.getDirection()).isEqualTo("EAST");
    assertThat(west.getFromRoomId()).isEqualTo(ids.eastRoom().toString());
    assertThat(west.getToRoomId()).isEqualTo(ids.startRoom().toString());
    assertThat(west.getDirection()).isEqualTo("WEST");
  }

  @Test
  void rejectsOldFixtureNamespaceAndNonGenesisSource() {
    when(base.target()).thenReturn(target);
    when(base.reference())
        .thenReturn(new DraftBaseReference(DraftBaseReference.Kind.GENESIS, UUID.randomUUID()));
    assertThatThrownBy(
            () -> PlayableDevTwoRoomWorldInput.build("dev", target, base, commit, 0, ids))
        .isInstanceOf(IllegalArgumentException.class);
    when(base.reference())
        .thenReturn(
            new DraftBaseReference(DraftBaseReference.Kind.AUTHORED_COMMIT, UUID.randomUUID()));
    assertThatThrownBy(
            () -> PlayableDevTwoRoomWorldInput.build("playable-dev", target, base, commit, 0, ids))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
