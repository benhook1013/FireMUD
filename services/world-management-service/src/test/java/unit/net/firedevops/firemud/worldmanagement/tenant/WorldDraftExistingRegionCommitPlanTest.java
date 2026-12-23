package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.gamedesign.v1.WorldDesignMutationRevision;
import net.firedevops.firemud.worldmanagement.tenant.WorldDesignPublicationFenceEvidence.OwnerBinding;
import net.firedevops.firemud.worldmanagement.v1.RegionDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignMutationOperation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignScopeType;
import net.firedevops.firemud.worldmanagement.v1.WorldFreshGraphDeclaration;
import org.junit.jupiter.api.Test;

class WorldDraftExistingRegionCommitPlanTest {
  private static final UUID TENANT = id(1);
  private static final UUID VERSION = id(2);
  private static final UUID REGION = id(3);
  private static final UUID COMMIT = id(4);
  private static final UUID REVISION = id(5);
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void preservesOriginalMixedOwnerBindingAndUuidPropertyPayloadWithoutGrantingApplication() {
    var original = binding(json(mutation()), units());
    var owner = owner();
    var plan = WorldDraftExistingRegionCommitPlan.create(original, owner);
    assertThat(plan.binding()).isSameAs(original);
    assertThat(plan.ownerBinding()).isSameAs(owner);
    assertThat(plan.revisions().getFirst().regionTemplateId()).isEqualTo(REGION);
    assertThat(plan.revisions().getFirst().mutation()).isEqualTo(mutation());
    plan.revisions().getFirst().mutation().toBuilder().setAggregateId(id(99).toString()).build();
    assertThat(plan.revisions().getFirst().mutation()).isEqualTo(mutation());
    assertThat(plan.binding().baseCommitId()).isEqualTo("exact-reviewed-base");
    assertThat(plan.binding().revisions().getFirst().payload()).isEqualTo("opaque-other-owner");
    assertThat(plan.revisions().getFirst().mutation().getRegion().getSpacingMultiplier()).isZero();
    // A pure existing-region plan does not widen the fresh writer's accepted input.
    assertThatIllegalArgumentException()
        .isThrownBy(() -> WorldDraftTopologyCommitPlan.create(original, owner));
  }

  @Test
  void rejectsNumericNoncanonicalAndDifferentSubtreeSelectors() {
    rejected(
        mutation().toBuilder().setAggregateId("17").setScopeId("17").build(),
        "Invalid UUID string: 17");
    for (String bad : List.of("1-1-1-1-1", new UUID(0, 0).toString())) {
      rejected(
          mutation().toBuilder().setAggregateId(bad).setScopeId(bad).build(),
          "Canonical nonzero UUID required; private numeric aliases are unsupported");
    }
    rejected(
        mutation().toBuilder().setScopeId(id(99).toString()).build(),
        "REGION_SUBTREE must select the same canonical REGION UUID");
  }

  @Test
  void rejectsWrongFamilyFreshDeclarationAndMissingRegionProperties() {
    String message =
        "Only an existing REGION property UPSERT without fresh/replacement declaration is supported";
    rejected(
        mutation().toBuilder()
            .setAggregateType(WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE)
            .build(),
        message);
    rejected(
        mutation().toBuilder()
            .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_ZONE_SUBTREE)
            .build(),
        message);
    rejected(
        mutation().toBuilder()
            .setOperation(WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_DELETE)
            .build(),
        message);
    rejected(mutation().toBuilder().clearRegion().build(), message);
    rejected(
        mutation().toBuilder()
            .setFreshGraphDeclaration(WorldFreshGraphDeclaration.getDefaultInstance())
            .build(),
        message);
  }

  @Test
  void rejectsChangedEnclosingCommitAndRevision() {
    String message = "REGION payload differs from its enclosing commit/revision identity";
    rejected(mutation().toBuilder().setCommitId(id(99).toString()).build(), message);
    rejected(mutation().toBuilder().setLogicalRevisionId(id(99).toString()).build(), message);
  }

  @Test
  void rejectsIncompleteChangedAndAdditionalEpochVector() {
    var original = units();
    String message =
        "Existing REGION input requires the exact complete aggregate/subtree epoch vector";
    rejected(binding(json(mutation()), original.subList(0, 1)), message);
    var changed = new ArrayList<>(original);
    changed.set(
        1,
        new AffectedUnit(
            Owner.WORLD_MANAGEMENT,
            "REGION",
            REGION.toString(),
            "REGION_SUBTREE",
            REGION.toString(),
            "8"));
    rejected(binding(json(mutation()), changed), message);
    changed = new ArrayList<>(original);
    changed.add(
        new AffectedUnit(
            Owner.WORLD_MANAGEMENT,
            "REGION",
            id(99).toString(),
            "AGGREGATE",
            id(99).toString(),
            "0"));
    rejected(binding(json(mutation()), changed), message);
  }

  @Test
  void rejectsEpochOverflowWithMatchingAffectedUnitVectors() {
    for (var overflow :
        List.of(
            mutation().toBuilder().setExpectedDraftRevisionEpoch(Long.MAX_VALUE).build(),
            mutation().toBuilder().setExpectedDraftScopeRevisionEpoch(Long.MAX_VALUE).build())) {
      var binding =
          binding(
              json(overflow),
              units(
                  overflow.getExpectedDraftRevisionEpoch(),
                  overflow.getExpectedDraftScopeRevisionEpoch()));
      assertThatIllegalArgumentException()
          .isThrownBy(() -> WorldDraftExistingRegionCommitPlan.create(binding, owner()))
          .withMessage("REGION epochs must be nonnegative and incrementable");
    }
    var incrementable =
        mutation().toBuilder()
            .setExpectedDraftRevisionEpoch(Long.MAX_VALUE - 1)
            .setExpectedDraftScopeRevisionEpoch(Long.MAX_VALUE - 1)
            .build();
    var binding = binding(json(incrementable), units(Long.MAX_VALUE - 1, Long.MAX_VALUE - 1));
    assertThat(WorldDraftExistingRegionCommitPlan.create(binding, owner()).revisions()).hasSize(1);
  }

  @Test
  void rejectsNegativeScopeEpochAndInvalidPropertyLimits() {
    // DraftCommitBinding rejects negative vector counters before the plan can read them.
    // Keep a valid enclosing vector and assert the plan's distinct payload-epoch refusal.
    var negative = mutation().toBuilder().setExpectedDraftScopeRevisionEpoch(-1).build();
    rejected(
        binding(json(negative), units()), "REGION epochs must be nonnegative and incrementable");
    for (var bad :
        List.of(
            mutation().getRegion().toBuilder().setName(" ").build(),
            mutation().getRegion().toBuilder().setName("x".repeat(101)).build(),
            mutation().getRegion().toBuilder().setWeather("x".repeat(51)).build(),
            mutation().getRegion().toBuilder().setGeneratorType("x".repeat(51)).build(),
            mutation().getRegion().toBuilder().setSpacingMultiplier(-1).build(),
            mutation().getRegion().toBuilder().setShardId(-1).build())) {
      rejected(
          mutation().toBuilder().setRegion(bad).build(),
          "REGION properties exceed storage constraints");
    }
  }

  @Test
  void rejectsWrongTenantVersionAndSourceOwnerAssociation() {
    var original = binding(json(mutation()), units());
    for (var target :
        List.of(
            new DraftCommitBinding.TargetProof(
                id(99), VERSION, 901, "source", 801, "source", "NEW_GAME_ROW"),
            new DraftCommitBinding.TargetProof(
                TENANT, id(99), 901, "source", 801, "source", "NEW_GAME_ROW"),
            new DraftCommitBinding.TargetProof(
                TENANT, VERSION, 902, "source", 801, "source", "NEW_GAME_ROW"))) {
      rejected(
          DraftCommitBinding.create(
              target,
              original.requestId(),
              COMMIT,
              original.baseCommitId(),
              original.revisions(),
              original.affectedUnits()),
          "Existing REGION input differs from its retained authored target/source");
    }
  }

  @Test
  void rejectsMalformedJsonAndNonObjectPayloads() {
    rejected(binding("{", units()), "Invalid complete REGION payload");
    for (String bad : List.of("null", "[]")) {
      rejected(binding(bad, units()), "REGION payload must be a strict JSON object");
    }
  }

  @Test
  void rejectsDuplicateUnknownAndTrailingJsonOnAnOtherwiseValidMutation() {
    String valid = json(mutation());
    var control = WorldDraftExistingRegionCommitPlan.create(binding(valid, units()), owner());
    assertThat(control.revisions().getFirst().mutation()).isEqualTo(mutation());
    assertThat(valid).contains("\"commitId\"");
    String objectPrefix = valid.substring(0, valid.lastIndexOf('}'));
    for (String bad :
        List.of(
            objectPrefix + ",\"unknown\":true}",
            objectPrefix + ",\"commitId\":\"" + COMMIT + "\"}",
            valid + "\n{}")) {
      var candidate = binding(bad, units());
      assertThatIllegalArgumentException()
          .isThrownBy(() -> WorldDraftExistingRegionCommitPlan.create(candidate, owner()))
          .withMessage("Invalid complete REGION payload");
    }
  }

  @Test
  void rejectsRepeatedRegionMutationsRatherThanGuessingUpdateOrder() {
    var original = binding(json(mutation()), units());
    var revisions = new ArrayList<>(original.revisions());
    revisions.add(
        new DraftCommitBinding.RevisionPayload(
            "2",
            id(99),
            Owner.WORLD_MANAGEMENT,
            json(mutation().toBuilder().setLogicalRevisionId(id(99).toString()).build())));
    rejected(
        DraftCommitBinding.create(
            original.target(),
            original.requestId(),
            COMMIT,
            original.baseCommitId(),
            revisions,
            original.affectedUnits()),
        "Repeated REGION target or revision identity is unsupported");
  }

  @Test
  void acceptsOrderedDistinctRegionBatchWithExactFourTupleVectorAndDefensiveInput() {
    var original = binding(json(mutation()), units());
    var second =
        mutation().toBuilder()
            .setAggregateId(id(97).toString())
            .setScopeId(id(97).toString())
            .setLogicalRevisionId(id(98).toString())
            .build();
    var revisions = new ArrayList<>(original.revisions());
    revisions.add(
        new DraftCommitBinding.RevisionPayload("2", id(98), Owner.WORLD_MANAGEMENT, json(second)));
    var vector = new ArrayList<>(original.affectedUnits());
    for (var unit : units()) {
      vector.add(
          new AffectedUnit(
              unit.owner(),
              unit.aggregateType(),
              id(97).toString(),
              unit.scopeType(),
              id(97).toString(),
              unit.expectedEpoch()));
    }
    var binding =
        DraftCommitBinding.create(
            original.target(),
            original.requestId(),
            COMMIT,
            original.baseCommitId(),
            revisions,
            vector);
    var plan = WorldDraftExistingRegionCommitPlan.create(binding, owner());
    assertThat(plan.revisions()).hasSize(2);
    assertThat(plan.revisions().stream().map(value -> value.regionTemplateId()).toList())
        .containsExactly(REGION, id(97));
    assertThat(plan.binding()).isEqualTo(binding);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> plan.revisions().clear())
        .isInstanceOf(UnsupportedOperationException.class);
    for (var incomplete : List.of(vector.subList(0, vector.size() - 1), original.affectedUnits())) {
      rejected(
          DraftCommitBinding.create(
              original.target(),
              original.requestId(),
              COMMIT,
              original.baseCommitId(),
              revisions,
              incomplete),
          "Existing REGION input requires the exact complete aggregate/subtree epoch vector");
    }
  }

  private static WorldDesignMutationRevision mutation() {
    return WorldDesignMutationRevision.newBuilder()
        .setCommitId(COMMIT.toString())
        .setLogicalRevisionId(REVISION.toString())
        .setAggregateType(WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION)
        .setAggregateId(REGION.toString())
        .setScopeId(REGION.toString())
        .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_REGION_SUBTREE)
        .setOperation(WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_UPSERT)
        .setExpectedDraftRevisionEpoch(4)
        .setExpectedDraftScopeRevisionEpoch(7)
        .setRegion(
            RegionDesignMutation.newBuilder()
                .setName("Updated region")
                .setWeather("rain")
                .setGeneratorType("islands")
                .setSpacingMultiplier(0)
                .setShardId(2))
        .build();
  }

  private static List<AffectedUnit> units() {
    return units(4, 7);
  }

  private static List<AffectedUnit> units(long aggregateEpoch, long scopeEpoch) {
    return List.of(
        new AffectedUnit(
            Owner.WORLD_MANAGEMENT,
            "REGION",
            REGION.toString(),
            "AGGREGATE",
            REGION.toString(),
            Long.toString(aggregateEpoch)),
        new AffectedUnit(
            Owner.WORLD_MANAGEMENT,
            "REGION",
            REGION.toString(),
            "REGION_SUBTREE",
            REGION.toString(),
            Long.toString(scopeEpoch)));
  }

  private static DraftCommitBinding binding(String payload, List<AffectedUnit> units) {
    var completeUnits = new ArrayList<>(units);
    completeUnits.add(
        new AffectedUnit(
            Owner.GAME_LOGIC, "SCRIPT", "other-script", "AGGREGATE", "other-script", "0"));
    return DraftCommitBinding.create(
        new DraftCommitBinding.TargetProof(
            TENANT, VERSION, 901, "source", 801, "source", "NEW_GAME_ROW"),
        id(6),
        COMMIT,
        "exact-reviewed-base",
        List.of(
            new DraftCommitBinding.RevisionPayload(
                "0", id(7), Owner.GAME_LOGIC, "opaque-other-owner"),
            new DraftCommitBinding.RevisionPayload("1", REVISION, Owner.WORLD_MANAGEMENT, payload)),
        completeUnits);
  }

  private static OwnerBinding owner() {
    return new OwnerBinding(
        "firemud", TENANT, VERSION, id(50), 901, id(51), id(52), DIGEST, id(53), DIGEST, DIGEST);
  }

  private static String json(WorldDesignMutationRevision mutation) {
    try {
      return JsonFormat.printer().print(mutation);
    } catch (InvalidProtocolBufferException invalid) {
      throw new IllegalArgumentException(invalid);
    }
  }

  private static void rejected(WorldDesignMutationRevision mutation, String message) {
    String aggregateType =
        mutation.getAggregateType().name().substring("WORLD_DESIGN_AGGREGATE_TYPE_".length());
    String scopeType =
        mutation.getScopeType().name().substring("WORLD_DESIGN_SCOPE_TYPE_".length());
    var vector =
        List.of(
            new AffectedUnit(
                Owner.WORLD_MANAGEMENT,
                aggregateType,
                mutation.getAggregateId(),
                "AGGREGATE",
                mutation.getAggregateId(),
                Long.toString(mutation.getExpectedDraftRevisionEpoch())),
            new AffectedUnit(
                Owner.WORLD_MANAGEMENT,
                aggregateType,
                mutation.getAggregateId(),
                scopeType,
                mutation.getScopeId(),
                Long.toString(mutation.getExpectedDraftScopeRevisionEpoch())));
    rejected(binding(json(mutation), vector), message);
  }

  private static void rejected(DraftCommitBinding binding, String message) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> WorldDraftExistingRegionCommitPlan.create(binding, owner()))
        .withMessage(message);
  }

  private static UUID id(int value) {
    return UUID.fromString(String.format("%08d-0000-4000-8000-%012d", value, value));
  }
}
