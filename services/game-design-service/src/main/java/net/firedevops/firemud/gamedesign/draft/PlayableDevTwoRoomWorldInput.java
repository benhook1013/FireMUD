package net.firedevops.firemud.gamedesign.draft;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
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
 * Pure initial authored input for the ordinary playable-dev two-room World, a schoolroom and a
 * forest clearing. It creates no owner identity, actor, Draft commit, authorization, digest,
 * release, placement or runtime state.
 */
public final class PlayableDevTwoRoomWorldInput {
  private static final String AGGREGATE_PREFIX = "WORLD_DESIGN_AGGREGATE_TYPE_";

  private PlayableDevTwoRoomWorldInput() {}

  /**
   * Stable caller-authored template and logical revision IDs, retained with the original proposal.
   * These are not runtime IDs or already-applied owner allocations.
   */
  public record InputIds(
      UUID region,
      UUID zone,
      UUID startRoom,
      UUID eastRoom,
      UUID eastExit,
      UUID westExit,
      List<UUID> logicalRevisions) {
    public InputIds {
      logicalRevisions = List.copyOf(logicalRevisions);
      if (logicalRevisions.size() != 6) throw invalid();
      var all = new ArrayList<>(List.of(region, zone, startRoom, eastRoom, eastExit, westExit));
      all.addAll(logicalRevisions);
      if (all.stream().anyMatch(PlayableDevTwoRoomWorldInput::isNil)
          || new HashSet<>(all).size() != all.size()) throw invalid();
    }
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
   * target, stable original commit identity, and initial authored IDs. Fresh World input requires
   * zero expected epochs; the real World apply still verifies every aggregate and scope atomically.
   */
  public static Input build(
      String namespace,
      TargetProof target,
      GameDesignReviewedBaseEvidence reviewedBase,
      UUID commitId,
      int firstRevisionOrder,
      InputIds ids) {
    Objects.requireNonNull(target);
    Objects.requireNonNull(reviewedBase);
    Objects.requireNonNull(ids);
    if (!"playable-dev".equals(namespace)
        || !"NEW_GAME_ROW".equals(target.sourceProvenanceKind())
        || !target.equals(reviewedBase.target())
        || reviewedBase.reference().kind() != DraftBaseReference.Kind.GENESIS
        || isNil(commitId)
        || ids.logicalRevisions().contains(commitId)
        || List.of(
                ids.region(),
                ids.zone(),
                ids.startRoom(),
                ids.eastRoom(),
                ids.eastExit(),
                ids.westExit())
            .contains(commitId)
        || firstRevisionOrder < 0
        || firstRevisionOrder > Integer.MAX_VALUE - 5) {
      throw invalid();
    }
    var declaration = declaration(target, ids.startRoom());
    var mutations =
        List.of(
            mutation(
                    commitId,
                    ids,
                    0,
                    ids.region(),
                    WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION)
                .setRegion(RegionDesignMutation.newBuilder().setName("School and Forest"))
                .setFreshGraphDeclaration(declaration)
                .build(),
            mutation(
                    commitId,
                    ids,
                    1,
                    ids.zone(),
                    WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE)
                .setZone(
                    ZoneDesignMutation.newBuilder()
                        .setRegionId(ids.region().toString())
                        .setName("School Grounds"))
                .build(),
            mutation(
                    commitId,
                    ids,
                    2,
                    ids.startRoom(),
                    WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM)
                .setRoom(
                    RoomDesignMutation.newBuilder()
                        .setZoneId(ids.zone().toString())
                        .setName("Schoolroom")
                        .setDescription(
                            "Rows of small desks face a chalkboard. The door in the east wall opens onto tall trees."))
                .build(),
            mutation(
                    commitId,
                    ids,
                    3,
                    ids.eastRoom(),
                    WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM)
                .setRoom(
                    RoomDesignMutation.newBuilder()
                        .setZoneId(ids.zone().toString())
                        .setName("Forest Clearing")
                        .setDescription(
                            "Tall pines ring a patch of sunlit grass. A worn path leads west to the school door."))
                .build(),
            mutation(
                    commitId,
                    ids,
                    4,
                    ids.eastExit(),
                    WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT)
                .setRoomExit(
                    RoomExitDesignMutation.newBuilder()
                        .setFromRoomId(ids.startRoom().toString())
                        .setToRoomId(ids.eastRoom().toString())
                        .setDirection("EAST"))
                .build(),
            mutation(
                    commitId,
                    ids,
                    5,
                    ids.westExit(),
                    WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT)
                .setRoomExit(
                    RoomExitDesignMutation.newBuilder()
                        .setFromRoomId(ids.eastRoom().toString())
                        .setToRoomId(ids.startRoom().toString())
                        .setDirection("WEST"))
                .build());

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
              ids.region().toString(),
              "0"));
    }
    return new Input(revisions, affected);
  }

  private static WorldDesignMutationRevision.Builder mutation(
      UUID commitId, InputIds ids, int position, UUID aggregate, WorldDesignAggregateType type) {
    return WorldDesignMutationRevision.newBuilder()
        .setCommitId(commitId.toString())
        .setLogicalRevisionId(ids.logicalRevisions().get(position).toString())
        .setAggregateId(aggregate.toString())
        .setAggregateType(type)
        .setOperation(WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_UPSERT)
        .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_REGION_SUBTREE)
        .setScopeId(ids.region().toString());
  }

  private static WorldFreshGraphDeclaration declaration(TargetProof target, UUID startRoom) {
    var result =
        WorldFreshGraphDeclaration.newBuilder()
            .setTenantId(target.canonicalTenantId().toString())
            .setVersionId(target.canonicalVersionId().toString())
            .setStartLocation(
                RoomTemplateRef.newBuilder()
                    .setTenantId(target.canonicalTenantId().toString())
                    .setVersionId(target.canonicalVersionId().toString())
                    .setRoomTemplateId(startRoom.toString()));
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION, 1);
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE, 1);
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM, 2);
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT, 2);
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

  private static boolean isNil(UUID id) {
    return id == null || id.equals(new UUID(0L, 0L));
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact initial playable-dev two-room Draft input required");
  }
}
