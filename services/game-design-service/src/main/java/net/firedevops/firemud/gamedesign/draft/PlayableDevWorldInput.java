package net.firedevops.firemud.gamedesign.draft;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.gamedesign.v1.WorldDesignMutationRevision;
import net.firedevops.firemud.worldmanagement.v1.RegionDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.RoomDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.RoomExitDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.RoomTemplateRef;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignMutationOperation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignScopeType;
import net.firedevops.firemud.worldmanagement.v1.WorldFreshGraphDeclaration;
import net.firedevops.firemud.worldmanagement.v1.WorldFreshGraphFamilyCount;
import net.firedevops.firemud.worldmanagement.v1.WorldInboundSourceClosureDeclaration;
import net.firedevops.firemud.worldmanagement.v1.WorldInboundSourceFamily;
import net.firedevops.firemud.worldmanagement.v1.WorldInboundSourceFamilyCount;
import net.firedevops.firemud.worldmanagement.v1.ZoneDesignMutation;

/**
 * Pure initial authored input for one playable-dev World from its content file. It creates no owner
 * identity, actor, Draft commit, authorization, digest, release, placement or runtime state.
 */
public final class PlayableDevWorldInput {
  private static final String AGGREGATE_PREFIX = "WORLD_DESIGN_AGGREGATE_TYPE_";
  private static final String PLACE_SCHEMA = "playable-dev-authored-place/v1";

  private PlayableDevWorldInput() {}

  /**
   * The permanent ID of one authored place. It depends only on the game and the place's own key, so
   * the same key is the same place in every version of that game, and a changed world can keep each
   * character where they stand. Never change this derivation once a kept world exists.
   */
  static UUID placeId(TargetProof target, String kind, String key) {
    return DevReviewedDraftProposal.derivedId(
        PLACE_SCHEMA, kind, target.canonicalTenantId().toString(), key);
  }

  static UUID roomId(TargetProof target, String key) {
    return placeId(target, "room", key);
  }

  /** Exact full owner-typed proposal elements; ordering follows the actual GD revision prefix. */
  public record Input(List<RevisionPayload> revisions, List<AffectedUnit> affectedUnits) {
    public Input {
      revisions = List.copyOf(revisions);
      affectedUnits = List.copyOf(affectedUnits);
    }
  }

  /**
   * The caller supplies the real independently resolved reviewed GENESIS evidence, exact canonical
   * target, stable original commit identity, and its operation's revision IDs. Fresh World input
   * requires zero expected epochs; the real World apply still verifies every aggregate and scope
   * atomically.
   */
  public static Input build(
      String namespace,
      TargetProof target,
      GameDesignReviewedBaseEvidence reviewedBase,
      UUID commitId,
      int firstRevisionOrder,
      IntFunction<UUID> revisionIds,
      String regionName,
      WorldContent content) {
    Objects.requireNonNull(target);
    Objects.requireNonNull(reviewedBase);
    Objects.requireNonNull(revisionIds);
    Objects.requireNonNull(content);
    if (!"playable-dev".equals(namespace)
        || !"NEW_GAME_ROW".equals(target.sourceProvenanceKind())
        || !target.equals(reviewedBase.target())
        || reviewedBase.reference().kind() != DraftBaseReference.Kind.GENESIS
        || commitId == null
        || commitId.equals(new UUID(0L, 0L))
        || firstRevisionOrder < 0) {
      throw new IllegalArgumentException("Exact initial playable-dev Draft input required");
    }
    UUID region = placeId(target, "region", "region");
    var mutations = new ArrayList<WorldDesignMutationRevision>();
    var elements = new Elements(commitId, region, revisionIds, mutations);
    elements.add(
        region,
        WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION,
        element ->
            element
                .setRegion(RegionDesignMutation.newBuilder().setName(regionName))
                .setFreshGraphDeclaration(declaration(target, content)));
    content
        .zones()
        .forEach((key, name) ->
            elements.add(
                placeId(target, "zone", key),
                WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE,
                element ->
                    element.setZone(
                        ZoneDesignMutation.newBuilder()
                            .setRegionId(region.toString())
                            .setName(name))));
    content
        .rooms()
        .forEach((key, room) ->
            elements.add(
                roomId(target, key),
                WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM,
                element ->
                    element.setRoom(
                        RoomDesignMutation.newBuilder()
                            .setZoneId(placeId(target, "zone", room.zone()).toString())
                            .setName(room.name())
                            .setDescription(room.description()))));
    content
        .rooms()
        .forEach((key, room) ->
            room.exits()
                .forEach((direction, destination) ->
                    elements.add(
                        placeId(target, "exit", key + "/" + direction.word()),
                        WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT,
                        element ->
                            element.setRoomExit(
                                RoomExitDesignMutation.newBuilder()
                                    .setFromRoomId(roomId(target, key).toString())
                                    .setToRoomId(roomId(target, destination).toString())
                                    .setDirection(direction.name())))));

    var revisions = new ArrayList<RevisionPayload>();
    var affected = new ArrayList<AffectedUnit>();
    for (var mutation : mutations) {
      String payload;
      try {
        payload = JsonFormat.printer().omittingInsignificantWhitespace().print(mutation);
      } catch (InvalidProtocolBufferException failure) {
        throw new IllegalStateException("Typed World revision could not be serialized", failure);
      }
      revisions.add(
          new RevisionPayload(
              Integer.toString(firstRevisionOrder + revisions.size()),
              UUID.fromString(mutation.getLogicalRevisionId()),
              Owner.WORLD_MANAGEMENT,
              payload));
      String family = mutation.getAggregateType().name().substring(AGGREGATE_PREFIX.length());
      affected.add(
          new AffectedUnit(
              Owner.WORLD_MANAGEMENT,
              family,
              mutation.getAggregateId(),
              "AGGREGATE",
              mutation.getAggregateId(),
              "0"));
      affected.add(
          new AffectedUnit(
              Owner.WORLD_MANAGEMENT,
              family,
              mutation.getAggregateId(),
              "REGION_SUBTREE",
              region.toString(),
              "0"));
    }
    return new Input(revisions, affected);
  }

  private record Elements(
      UUID commitId,
      UUID region,
      IntFunction<UUID> revisionIds,
      List<WorldDesignMutationRevision> mutations) {
    void add(
        UUID aggregate,
        WorldDesignAggregateType type,
        Consumer<WorldDesignMutationRevision.Builder> payload) {
      var element =
          WorldDesignMutationRevision.newBuilder()
              .setCommitId(commitId.toString())
              .setLogicalRevisionId(revisionIds.apply(mutations.size()).toString())
              .setAggregateId(aggregate.toString())
              .setAggregateType(type)
              .setOperation(WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_UPSERT)
              .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_REGION_SUBTREE)
              .setScopeId(region.toString());
      payload.accept(element);
      mutations.add(element.build());
    }
  }

  private static WorldFreshGraphDeclaration declaration(TargetProof target, WorldContent content) {
    int exits = content.rooms().values().stream().mapToInt(room -> room.exits().size()).sum();
    var result =
        WorldFreshGraphDeclaration.newBuilder()
            .setTenantId(target.canonicalTenantId().toString())
            .setVersionId(target.canonicalVersionId().toString())
            .setStartLocation(
                RoomTemplateRef.newBuilder()
                    .setTenantId(target.canonicalTenantId().toString())
                    .setVersionId(target.canonicalVersionId().toString())
                    .setRoomTemplateId(roomId(target, content.start()).toString()));
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION, 1);
    count(
        result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE, content.zones().size());
    count(
        result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM, content.rooms().size());
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT, exits);
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_GENERATION_RULE, 0);
    count(
        result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_WORLD_ENTITY_SPAWN_BINDING, 0);
    var inbound = WorldInboundSourceClosureDeclaration.newBuilder().setSchemaVersion(1);
    for (var family :
        List.of(
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ROOT,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ATTACHMENT,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_SELECTION,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_BINDING,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_HOOK,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_SCRIPT_REFERENCE,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_TARGET_BINDING)) {
      inbound.addFamilyCounts(
          WorldInboundSourceFamilyCount.newBuilder().setFamily(family).setCount(0));
    }
    return result.setInboundSourceClosure(inbound).build();
  }

  private static void count(
      WorldFreshGraphDeclaration.Builder result, WorldDesignAggregateType family, int count) {
    result.addFamilyCounts(
        WorldFreshGraphFamilyCount.newBuilder().setFamily(family).setCount(count));
  }
}
