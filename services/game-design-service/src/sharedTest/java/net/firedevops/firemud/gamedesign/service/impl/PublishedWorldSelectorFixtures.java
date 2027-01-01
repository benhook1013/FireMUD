package net.firedevops.firemud.gamedesign.service.impl;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.Outcome;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceKind;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.WorldDraftTerminalReadEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence;
import net.firedevops.firemud.common.world.RoomTemplateRef;
import net.firedevops.firemud.common.world.WorldDraftStartLocationEvidence;
import net.firedevops.firemud.common.world.WorldPublishedStartLocationEvidence;

/** Stipulated original Account/APPLIED component bytes; no live producer/currentness proof. */
public final class PublishedWorldSelectorFixtures {
  public static final String DEFAULT_BASE_REFERENCE = "base-1";

  private final TargetProof target;
  private final String baseReference;

  private PublishedWorldSelectorFixtures(TargetProof target) {
    this(target, DEFAULT_BASE_REFERENCE);
  }

  private PublishedWorldSelectorFixtures(TargetProof target, String baseReference) {
    this.target = target;
    this.baseReference = baseReference;
    this.TENANT_ID = target.canonicalTenantId();
    this.VERSION_ID = target.canonicalVersionId();
  }

  /** Rebuilds only the schema field of stipulated test evidence for contract boundary checks. */
  public static WorldPublishedStartLocationEvidence withDigestSchemaVersion(
      WorldPublishedStartLocationEvidence base, int digestSchemaVersion) {
    var original = base.request();
    var request =
        new WorldPublishedStartLocationEvidence.Request(
            original.targetNamespace(),
            original.canonicalTenantId(),
            original.canonicalVersionId(),
            original.intakeRequestId(),
            original.publicationFence(),
            original.publicationRequestId(),
            original.requestDigest(),
            original.versionStateEpoch(),
            original.publishWorkflowId(),
            original.appliedCommitId(),
            original.contentDigest(),
            digestSchemaVersion,
            original.worldAffectedTuples());
    return new WorldPublishedStartLocationEvidence(
        request,
        base.selectorReceiptBytes(),
        base.originalAccountBindingBytes(),
        base.appliedResultBytes());
  }

  /** The Draft that {@link #evidence(TargetProof, String)} selects. */
  public static DraftCommitBinding freshDraft(TargetProof target, String baseReference)
      throws Exception {
    return new PublishedWorldSelectorFixtures(target, baseReference).freshGraphBinding();
  }

  /** The Account binding and APPLIED result behind World's stipulated evidence for this Draft. */
  public static DraftAuthorizationFenceBinding.OwnerReadback originalOwner(DraftCommitBinding draft)
      throws Exception {
    return new PublishedWorldSelectorFixtures(draft.target(), draft.baseCommitId())
        .ownerReadback(draft);
  }

  /** World's stipulated APPLIED result for this Draft, which the evidence names by digest. */
  public static byte[] appliedResultBytes(DraftCommitBinding draft) throws Exception {
    return originalOwner(draft).result();
  }

  public static WorldPublishedStartLocationEvidence evidence(TargetProof target) throws Exception {
    return new PublishedWorldSelectorFixtures(target).build();
  }

  /**
   * Stipulated fresh selected-full World input; schema 4 is present from its first construction.
   * This fixture does not claim that a live World producer computed or authorized the evidence.
   */
  public static WorldPublishedStartLocationEvidence selectedFullSeed(
      TargetProof target, String baseReference) throws Exception {
    net.firedevops.firemud.common.authoring.DraftBaseReference.parse(baseReference);
    var fixture = new PublishedWorldSelectorFixtures(target, baseReference);
    return fixture.build(
        fixture.freshGraphBinding(),
        AuthoredWorldReleaseAttestationEvidence.SELECTED_FULL_SCHEMA_VERSION);
  }

  public static WorldPublishedStartLocationEvidence evidence(
      TargetProof target, String baseReference) throws Exception {
    net.firedevops.firemud.common.authoring.DraftBaseReference.parse(baseReference);
    return new PublishedWorldSelectorFixtures(target, baseReference).build();
  }

  /** Adds an explicitly isolated World graph application to the exact supplied Draft binding. */
  public static DraftCommitBinding withIsolatedFreshWorldGraph(DraftCommitBinding binding)
      throws Exception {
    var fixture = new PublishedWorldSelectorFixtures(binding.target(), binding.baseCommitId());
    var revisions = new ArrayList<>(binding.revisions());
    revisions.addAll(fixture.freshWorldRevisions(binding.commitId(), revisions.size()));
    var affectedUnits = new ArrayList<>(binding.affectedUnits());
    affectedUnits.addAll(fixture.freshWorldAffectedUnits());
    return DraftCommitBinding.create(
        binding.target(),
        binding.requestId(),
        binding.commitId(),
        binding.baseCommitId(),
        revisions,
        affectedUnits);
  }

  /** Stipulates Account and World inputs for this exact binding; this is not producer proof. */
  public static WorldPublishedStartLocationEvidence evidence(
      TargetProof target, DraftCommitBinding draft) throws Exception {
    if (!target.equals(draft.target())) {
      throw new IllegalArgumentException("Isolated World evidence target differs from Draft");
    }
    return new PublishedWorldSelectorFixtures(target, draft.baseCommitId()).build(draft);
  }

  public static List<net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto>
      participants(long versionId, WorldPublishedStartLocationEvidence evidence) {
    return participants(
        versionId, evidence, AuthoredWorldReleaseAttestationEvidence.SCHEMA_VERSION);
  }

  public static List<net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto>
      participants(
          long versionId,
          WorldPublishedStartLocationEvidence evidence,
          int attestationSchemaVersion) {
    return net
        .firedevops
        .firemud
        .common
        .gamedesign
        .AuthoredWorldReleaseAttestationEvidence
        .requiredParticipantOrder()
        .stream()
        .map(owner ->
            new net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto(
                owner,
                Long.toString(versionId),
                null,
                evidence.request().appliedCommitId(),
                "WORLD_MANAGEMENT".equals(owner)
                    ? evidence.request().contentDigest()
                    : "c".repeat(64),
                AuthoredWorldReleaseAttestationEvidence.supportedParticipantDigestSchema(
                    owner, attestationSchemaVersion),
                "GAME_LOGIC".equals(owner) ? "sha256:" + "d".repeat(64) : null,
                null,
                null))
        .toList();
  }

  private DraftAuthorizationFenceBinding.OwnerReadback ownerReadback(DraftCommitBinding draft)
      throws Exception {
    return committedReadback(
        WorldDraftTerminalReadEvidence.Request.create("test", accountBinding(draft)), true);
  }

  private WorldPublishedStartLocationEvidence build() throws Exception {
    return build(freshGraphBinding());
  }

  private WorldPublishedStartLocationEvidence build(DraftCommitBinding draft) throws Exception {
    return build(draft, 3);
  }

  private WorldPublishedStartLocationEvidence build(
      DraftCommitBinding draft, int attestationSchemaVersion) throws Exception {
    var result = ownerReadback(draft);
    var applied = JSON.readTree(result.result());
    var tuples =
        draft.affectedUnits(DraftCommitBinding.Owner.WORLD_MANAGEMENT).stream()
            .sorted(
                Comparator.comparing(AffectedUnit::owner)
                    .thenComparing(AffectedUnit::aggregateType)
                    .thenComparing(AffectedUnit::aggregateId)
                    .thenComparing(AffectedUnit::scopeType)
                    .thenComparing(AffectedUnit::scopeId)
                    .thenComparing(AffectedUnit::expectedEpoch))
            .map(u ->
                new WorldPublishedStartLocationEvidence.OwnedAffectedTuple(
                    u.owner().name(),
                    u.aggregateType(),
                    u.aggregateId(),
                    u.scopeType(),
                    u.scopeId(),
                    u.expectedEpoch()))
            .toList();
    var request =
        new WorldPublishedStartLocationEvidence.Request(
            "test",
            draft.target().canonicalTenantId(),
            draft.target().canonicalVersionId(),
            uuid("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
            uuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
            "publication-request",
            "a".repeat(64),
            5L,
            "publish-workflow",
            draft.commitId().toString(),
            "b".repeat(64),
            attestationSchemaVersion,
            tuples);
    return WorldPublishedStartLocationEvidence.fromOwnerBytes(
        request,
        Base64.getDecoder().decode(applied.get("startLocationReceiptBase64").textValue()),
        result.fullBinding(),
        result.result());
  }

  private final UUID OPERATION_ID = uuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
  private final UUID REQUEST_ID = uuid("44444444-4444-4444-8444-444444444444");
  private final UUID COMMIT_ID = uuid("55555555-5555-4555-8555-555555555555");
  private final UUID FENCE_ID = uuid("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
  public static final UUID ACTOR_ID = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");
  private final UUID TENANT_ID;
  private final UUID VERSION_ID;
  private final UUID REVISION_ID = uuid("66666666-6666-4666-8666-666666666666");
  private final UUID REGION_TEMPLATE_ID = uuid("88888888-8888-4888-8888-888888888888");
  private final UUID ZONE_TEMPLATE_ID = uuid("99999999-9999-4999-8999-999999999999");
  private final UUID ROOM_TEMPLATE_ID = uuid("77777777-7777-4777-8777-777777777777");
  private final UUID REGION_REVISION_ID = uuid("12345678-1234-4234-8234-123456789001");
  private final UUID ZONE_REVISION_ID = uuid("12345678-1234-4234-8234-123456789002");
  private final UUID ROOM_REVISION_ID = uuid("12345678-1234-4234-8234-123456789003");
  private final tools.jackson.databind.ObjectMapper JSON =
      new tools.jackson.databind.ObjectMapper();

  private DraftAuthorizationFenceBinding.OwnerReadback committedReadback(
      WorldDraftTerminalReadEvidence.Request request, boolean freshGraph) throws Exception {
    var account = request.accountBinding();
    var draft =
        DraftCommitBinding.fromStored(
            new String(account.gameDesignBinding(), StandardCharsets.UTF_8), account.inputDigest());
    var operation = new ByteArrayOutputStream();
    var frames = new java.io.DataOutputStream(operation);
    java.util.function.Consumer<byte[]> frame =
        bytes -> {
          try {
            frames.writeInt(bytes.length);
            frames.write(bytes);
          } catch (java.io.IOException impossible) {
            throw new AssertionError(impossible);
          }
        };
    java.util.function.Consumer<String> text =
        value -> frame.accept(value.getBytes(StandardCharsets.UTF_8));
    text.accept("world-draft-terminal-operation/v1");
    for (UUID id :
        List.of(
            account.operationId(),
            account.requestId(),
            account.commitId(),
            account.fenceId(),
            account.tenantId(),
            account.versionId())) text.accept(id.toString());
    frame.accept(draft.canonicalBytes());
    for (String value :
        List.of(
            request.targetNamespace(),
            account.tenantId().toString(),
            account.versionId().toString(),
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            Long.toString(draft.target().gameDesignVersionRowId()),
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
            "a".repeat(64),
            "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
            "b".repeat(64),
            "c".repeat(64))) text.accept(value);
    text.accept(sha256(account.canonicalBytes()));
    frame.accept(account.canonicalBytes());
    byte[] graph = freshGraph ? graphBytes(request, draft) : historicalGraphBytes(account);
    String graphDigest = sha256(graph);
    var result = new java.util.LinkedHashMap<String, Object>();
    result.put(
        "schema", freshGraph ? "world-draft-graph-applied/v2" : "world-draft-graph-applied/v1");
    result.put("status", "APPLIED");
    result.put("operationBytesBase64", Base64.getEncoder().encodeToString(operation.toByteArray()));
    result.put("graphBytesBase64", Base64.getEncoder().encodeToString(graph));
    result.put("graphDigest", graphDigest);
    if (freshGraph) {
      var receipt = receipt(request, draft, graphDigest);
      byte[] receiptBytes = canonical(receipt);
      result.put("startLocationReceiptBase64", Base64.getEncoder().encodeToString(receiptBytes));
      result.put("startLocationReceiptDigest", receipt.get("receiptDigest").textValue());
    }
    result.put(
        "appliedEpochs",
        draft.affectedUnits(DraftCommitBinding.Owner.WORLD_MANAGEMENT).stream()
            .map(unit ->
                Map.of(
                    "aggregateType",
                    unit.aggregateType(),
                    "aggregateId",
                    unit.aggregateId(),
                    "scopeType",
                    unit.scopeType(),
                    "scopeId",
                    unit.scopeId(),
                    "expectedEpoch",
                    unit.expectedEpoch(),
                    "resultingEpoch",
                    new java.math.BigInteger(unit.expectedEpoch())
                        .add(java.math.BigInteger.ONE)
                        .toString()))
            .toList());
    return new DraftAuthorizationFenceBinding.OwnerReadback(
        Owner.WORLD,
        Outcome.COMMITTED,
        account.operationId(),
        account.commitId(),
        account.fenceId(),
        account.inputDigest(),
        account.canonicalBytes(),
        canonical(JSON.valueToTree(result)));
  }

  private DraftCommitBinding freshGraphBinding() throws Exception {
    return DraftCommitBinding.create(
        new TargetProof(
            TENANT_ID,
            VERSION_ID,
            target.gameDesignVersionRowId(),
            target.gameDesignVersionTenantKey(),
            target.sourceGameRowId(),
            target.sourceGameTenantKey(),
            target.sourceProvenanceKind()),
        REQUEST_ID,
        COMMIT_ID,
        baseReference,
        freshWorldRevisions(COMMIT_ID, 0),
        freshWorldAffectedUnits());
  }

  private List<RevisionPayload> freshWorldRevisions(UUID commitId, int revisionOffset)
      throws Exception {
    String declaration =
        JSON.writeValueAsString(
            Map.of(
                "tenantId", TENANT_ID.toString(),
                "versionId", VERSION_ID.toString(),
                "startLocation",
                    Map.of(
                        "tenantId", TENANT_ID.toString(),
                        "versionId", VERSION_ID.toString(),
                        "roomTemplateId", ROOM_TEMPLATE_ID.toString()),
                "familyCounts",
                    List.of(
                        Map.of("family", "WORLD_DESIGN_AGGREGATE_TYPE_REGION", "count", 1),
                        Map.of("family", "WORLD_DESIGN_AGGREGATE_TYPE_ZONE", "count", 1),
                        Map.of("family", "WORLD_DESIGN_AGGREGATE_TYPE_ROOM", "count", 1),
                        Map.of("family", "WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT", "count", 0),
                        Map.of("family", "WORLD_DESIGN_AGGREGATE_TYPE_GENERATION_RULE", "count", 0),
                        Map.of(
                            "family",
                            "WORLD_DESIGN_AGGREGATE_TYPE_WORLD_ENTITY_SPAWN_BINDING",
                            "count",
                            0))));
    return List.of(
        new RevisionPayload(
            Integer.toString(revisionOffset),
            REGION_REVISION_ID,
            DraftCommitBinding.Owner.WORLD_MANAGEMENT,
            worldRevisionPayload(
                commitId,
                REGION_REVISION_ID,
                "WORLD_DESIGN_AGGREGATE_TYPE_REGION",
                REGION_TEMPLATE_ID,
                declaration)),
        new RevisionPayload(
            Integer.toString(revisionOffset + 1),
            ZONE_REVISION_ID,
            DraftCommitBinding.Owner.WORLD_MANAGEMENT,
            worldRevisionPayload(
                commitId,
                ZONE_REVISION_ID,
                "WORLD_DESIGN_AGGREGATE_TYPE_ZONE",
                ZONE_TEMPLATE_ID,
                null)),
        new RevisionPayload(
            Integer.toString(revisionOffset + 2),
            ROOM_REVISION_ID,
            DraftCommitBinding.Owner.WORLD_MANAGEMENT,
            worldRevisionPayload(
                commitId,
                ROOM_REVISION_ID,
                "WORLD_DESIGN_AGGREGATE_TYPE_ROOM",
                ROOM_TEMPLATE_ID,
                null)));
  }

  private List<AffectedUnit> freshWorldAffectedUnits() {
    return List.of(
            affected("REGION", REGION_TEMPLATE_ID, "REGION_SUBTREE", REGION_TEMPLATE_ID),
            affected("ZONE", ZONE_TEMPLATE_ID, "REGION_SUBTREE", REGION_TEMPLATE_ID),
            affected("ROOM", ROOM_TEMPLATE_ID, "ZONE_SUBTREE", ZONE_TEMPLATE_ID))
        .stream()
        .flatMap(List::stream)
        .toList();
  }

  private String worldRevisionPayload(
      UUID commitId, UUID revisionId, String family, UUID templateId, String declaration)
      throws Exception {
    var payload = new java.util.LinkedHashMap<String, Object>();
    payload.put("logicalRevisionId", revisionId.toString());
    payload.put("commitId", commitId.toString());
    payload.put("aggregateType", family);
    payload.put("aggregateId", templateId.toString());
    if (declaration != null) payload.put("freshGraphDeclaration", JSON.readTree(declaration));
    return JSON.writeValueAsString(payload);
  }

  private List<AffectedUnit> affected(
      String family, UUID templateId, String scopeType, UUID scopeId) {
    return List.of(
        new AffectedUnit(
            DraftCommitBinding.Owner.WORLD_MANAGEMENT,
            family,
            templateId.toString(),
            "AGGREGATE",
            templateId.toString(),
            "0"),
        new AffectedUnit(
            DraftCommitBinding.Owner.WORLD_MANAGEMENT,
            family,
            templateId.toString(),
            scopeType,
            scopeId.toString(),
            "0"));
  }

  private byte[] accountBinding(DraftCommitBinding draft) {
    byte[] draftBytes = draft.canonicalBytes();
    return new DraftAuthorizationFenceBinding(
            OPERATION_ID,
            draft.requestId(),
            draft.commitId(),
            FENCE_ID,
            ACTOR_ID,
            draft.target().canonicalTenantId(),
            draft.target().canonicalVersionId(),
            draft.baseCommitId(),
            "0",
            draftBytes,
            draftBytes,
            draft.digest(),
            List.of(
                new SourceEvidence(
                    SourceKind.GLOBAL_ROLES,
                    uuid("dddddddd-dddd-4ddd-8ddd-dddddddddddd").toString(),
                    null,
                    "1",
                    null,
                    null,
                    new byte[] {4, 5})))
        .canonicalBytes();
  }

  private byte[] graphBytes(
      WorldDraftTerminalReadEvidence.Request request, DraftCommitBinding draft) throws Exception {
    var root = new java.util.LinkedHashMap<String, Object>();
    root.put("schemaVersion", "2");
    root.put("canonicalTenantId", draft.target().canonicalTenantId().toString());
    root.put("canonicalVersionId", draft.target().canonicalVersionId().toString());
    var rows = new java.util.ArrayList<Map<String, Object>>();
    int mappingId = 1;
    long privateRowKey = 101;
    for (RevisionPayload revision : draft.revisions()) {
      if (revision.owner() != DraftCommitBinding.Owner.WORLD_MANAGEMENT) continue;
      var mutation = JSON.readTree(revision.payload());
      String family =
          mutation.get("aggregateType").textValue().replace("WORLD_DESIGN_AGGREGATE_TYPE_", "");
      var mapping = new java.util.LinkedHashMap<String, Object>();
      mapping.put("id", mappingId++);
      mapping.put("target_namespace", request.targetNamespace());
      mapping.put("canonical_tenant_id", draft.target().canonicalTenantId().toString());
      mapping.put("canonical_version_id", draft.target().canonicalVersionId().toString());
      mapping.put("family", family);
      mapping.put("template_id", mutation.get("aggregateId").textValue());
      mapping.put("private_row_key", privateRowKey++);
      mapping.put("tenant_id", 11);
      mapping.put("version_id", 19);
      mapping.put("version_identity_operation_id", OPERATION_ID.toString());
      mapping.put("request_id", draft.requestId().toString());
      mapping.put("commit_id", draft.commitId().toString());
      mapping.put("revision_id", revision.revisionId().toString());
      mapping.put("revision_order", revision.revisionOrder());
      rows.add(Map.of("mapping", mapping, "content", Map.of()));
    }
    root.put("rows", rows);
    return JSON.writeValueAsBytes(root);
  }

  private byte[] historicalGraphBytes(DraftAuthorizationFenceBinding account) {
    throw new IllegalArgumentException("This fixture supplies only selector-bearing APPLIED v2");
  }

  private tools.jackson.databind.node.ObjectNode receipt(
      WorldDraftTerminalReadEvidence.Request request, DraftCommitBinding draft, String graphDigest)
      throws Exception {
    var account = request.accountBinding();
    var receipt =
        WorldDraftStartLocationEvidence.create(
            request.targetNamespace(),
            account.operationId(),
            account.requestId(),
            account.commitId(),
            account.fenceId(),
            sha256(account.canonicalBytes()),
            draft.digest(),
            new RoomTemplateRef(TENANT_ID, VERSION_ID, ROOM_TEMPLATE_ID),
            graphDigest);
    return (tools.jackson.databind.node.ObjectNode) JSON.readTree(receipt.canonicalBytes());
  }

  private byte[] canonical(tools.jackson.databind.JsonNode value) throws Exception {
    return net.firedevops.firemud.common.json.Rfc8785CanonicalJson.canonicalizeUtf8(
        JSON.writeValueAsString(value));
  }

  private String sha256(byte[] bytes) throws Exception {
    return "sha256:"
        + java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private UUID uuid(String value) {
    return UUID.fromString(value);
  }
}
