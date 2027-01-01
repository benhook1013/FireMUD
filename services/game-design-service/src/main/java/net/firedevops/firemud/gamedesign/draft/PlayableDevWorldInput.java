package net.firedevops.firemud.gamedesign.draft;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.IntFunction;
import net.firedevops.firemud.common.authoring.DraftBaseReference;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.WorldManifest;

/**
 * Pure initial authored input for one playable-dev World from its content file. It creates no owner
 * identity, actor, Draft commit, authorization, digest, release, placement or runtime state.
 */
public final class PlayableDevWorldInput {
  private static final String AGGREGATE_PREFIX = "WORLD_DESIGN_AGGREGATE_TYPE_";

  private PlayableDevWorldInput() {}

  /**
   * The permanent ID of one authored place. It depends only on the game and the place's own key, so
   * the same key is the same place in every version of that game, and a changed world can keep each
   * character where they stand. Never change this derivation once a kept world exists.
   */
  static UUID placeId(TargetProof target, String kind, String key) {
    return WorldManifest.placeId(target.canonicalTenantId(), kind, key);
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
      WorldManifest content) {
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
    var mutations = content.regionHeaders(target, commitId, revisionIds, regionName);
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
              mutation.getScopeId(),
              "0"));
    }
    return new Input(revisions, affected);
  }
}
