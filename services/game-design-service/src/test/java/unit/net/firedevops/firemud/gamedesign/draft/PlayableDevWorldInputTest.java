package net.firedevops.firemud.gamedesign.draft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.gamedesign.v1.WorldDesignMutationRevision;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

/** Pure proposal shape; controlled checked-base carrier only, no claim of applied owner state. */
class PlayableDevWorldInputTest {
  private final TargetProof target = target(UUID.randomUUID());
  private final UUID commit = UUID.randomUUID();
  private final List<UUID> revisionIds =
      IntStream.range(0, 6).mapToObj(index -> UUID.randomUUID()).toList();
  private final WorldContent content = WorldContentFixture.twoRooms();

  @Test
  void declaresTheAuthoredRoomsWaysAndStartAndNoEntityOrAutomationPopulation() {
    var input = build("playable-dev", target, DraftBaseReference.Kind.GENESIS);

    assertThat(input).isEqualTo(build("playable-dev", target, DraftBaseReference.Kind.GENESIS));
    assertThat(input.revisions()).hasSize(1);
    assertThat(input.affectedUnits()).hasSize(2).doesNotHaveDuplicates();
    var mutations = mutations(input);
    var region = mutations.getFirst().getAggregateId();
    for (int i = 0; i < mutations.size(); i++) {
      var revision = input.revisions().get(i);
      assertThat(revision.revisionOrder()).isEqualTo(Integer.toString(i + 3));
      assertThat(revision.revisionId()).isEqualTo(revisionIds.get(i));
      assertThat(revision.owner()).isEqualTo(Owner.WORLD_MANAGEMENT);
      var value = mutations.get(i);
      assertThat(value.getCommitId()).isEqualTo(commit.toString());
      assertThat(value.getScopeId()).isEqualTo(region);
      assertThat(value.getExpectedDraftRevisionEpoch()).isZero();
      assertThat(value.getExpectedDraftScopeRevisionEpoch()).isZero();
      assertThat(
              input.affectedUnits().stream()
                  .filter(unit -> unit.aggregateId().equals(value.getAggregateId())))
          .hasSize(2)
          .allMatch(unit -> unit.expectedEpoch().equals("0"));
    }
    String hall = PlayableDevWorldInput.roomId(target, "hall").toString();
    assertThat(content.manifest().parts())
        .singleElement()
        .satisfies(part -> {
          assertThat(part.zone()).isEqualTo("house");
          assertThat(part.region()).isEqualTo("region");
        });

    assertThat(mutations.stream().filter(WorldDesignMutationRevision::hasFreshGraphDeclaration))
        .hasSize(1);
    var declaration = mutations.getFirst().getFreshGraphDeclaration();
    assertThat(declaration.getStartLocation().getRoomTemplateId()).isEqualTo(hall);
    assertThat(declaration.getFamilyCountsList())
        .extracting(family -> family.getFamily(), family -> family.getCount())
        .containsExactlyInAnyOrder(
            count("REGION", 1),
            count("ZONE", 1),
            count("ROOM", 2),
            count("ROOM_EXIT", 2),
            count("GENERATION_RULE", 0),
            count("WORLD_ENTITY_SPAWN_BINDING", 0));
    assertThat(declaration.getInboundSourceClosure().getFamilyCountsList())
        .hasSize(7)
        .allMatch(family -> family.getCount() == 0);
  }

  /**
   * A kept world depends on this: a character stands in a room by its ID, so a later version of the
   * game must give the same key the same ID whatever else about the place has changed.
   */
  @Test
  void aPlaceKeepsItsIdInEveryVersionOfItsGameAndSharesItWithNoOtherGame() {
    var game = UUID.fromString("11111111-1111-4111-8111-111111111111");
    var first = target(game);
    var second = target(game);
    assertThat(first.canonicalVersionId()).isNotEqualTo(second.canonicalVersionId());

    assertThat(places(first)).isEqualTo(places(second)).doesNotHaveDuplicates();
    assertThat(places(target(UUID.randomUUID()))).doesNotContainAnyElementsOf(places(first));
    assertThat(PlayableDevWorldInput.placeId(first, "zone", "hall"))
        .isNotEqualTo(PlayableDevWorldInput.roomId(first, "hall"));
    // Not to be updated: another value here would lose the place of every character in a kept
    // world.
    assertThat(PlayableDevWorldInput.roomId(first, "hall"))
        .isEqualTo(UUID.fromString("17e12c56-5543-855e-bede-5ef950b70577"));
  }

  @Test
  void rejectsOldFixtureNamespaceAndNonGenesisSource() {
    assertThatThrownBy(() -> build("dev", target, DraftBaseReference.Kind.GENESIS))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> build("playable-dev", target, DraftBaseReference.Kind.AUTHORED_COMMIT))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private List<String> places(TargetProof target) {
    var places = new ArrayList<String>();
    content.regions().keySet().forEach(key -> places.add(place(target, "region", key)));
    content.zones().keySet().forEach(key -> places.add(place(target, "zone", key)));
    content
        .rooms()
        .forEach((key, room) -> {
          places.add(place(target, "room", key));
          room.exits()
              .keySet()
              .forEach(way -> places.add(place(target, "exit", key + "/" + way.word())));
        });
    assertThat(places)
        .hasSize(6)
        .containsAll(
            mutations(build("playable-dev", target, DraftBaseReference.Kind.GENESIS)).stream()
                .map(WorldDesignMutationRevision::getAggregateId)
                .toList());
    return places;
  }

  private static String place(TargetProof target, String kind, String key) {
    return PlayableDevWorldInput.placeId(target, kind, key).toString();
  }

  private PlayableDevWorldInput.Input build(
      String namespace, TargetProof target, DraftBaseReference.Kind kind) {
    var base = mock(GameDesignReviewedBaseEvidence.class);
    when(base.target()).thenReturn(target);
    when(base.reference()).thenReturn(new DraftBaseReference(kind, UUID.randomUUID()));
    return PlayableDevWorldInput.build(
        namespace, target, base, commit, 3, revisionIds::get, "Test World", content.manifest());
  }

  private static TargetProof target(UUID tenant) {
    return new TargetProof(
        tenant, UUID.randomUUID(), 7L, tenant.toString(), 1L, tenant.toString(), "NEW_GAME_ROW");
  }

  private static Tuple count(String family, int count) {
    return tuple(WorldDesignAggregateType.valueOf("WORLD_DESIGN_AGGREGATE_TYPE_" + family), count);
  }

  private static List<WorldDesignMutationRevision> mutations(PlayableDevWorldInput.Input input) {
    return input.revisions().stream()
        .map(revision -> {
          var decoded = WorldDesignMutationRevision.newBuilder();
          try {
            JsonFormat.parser().merge(revision.payload(), decoded);
          } catch (InvalidProtocolBufferException failure) {
            throw new AssertionError(failure);
          }
          return decoded.build();
        })
        .toList();
  }
}
