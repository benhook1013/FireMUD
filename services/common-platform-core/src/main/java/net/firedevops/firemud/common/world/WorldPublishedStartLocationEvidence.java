package net.firedevops.firemud.common.world;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.Outcome;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.WorldDraftTerminalReadEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.publication.RecentlyDecoded;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exact World selector readback for an immutable frozen publication selection.
 *
 * <p>It names the selected world by digest and never repeats its content, because every launch and
 * PLAY record carries it. {@link #fromOwnerBytes} checks the complete original bytes once, when they
 * come from World.
 *
 * <p>This evidence does not establish current Account permission, complete release evidence,
 * activation, or admission. Decoding and relation checks do not authenticate the producer. The
 * explicit mTLS client is responsible for authenticating World before accepting it.
 */
public record WorldPublishedStartLocationEvidence(
    Request request,
    byte[] selectorReceiptBytes,
    String appliedResultDigest) {
  public static final String SCHEMA = "world-published-start-location-evidence/v2";
  private static final Set<String> EVIDENCE_FIELDS =
      Set.of("schema", "request", "selectorReceiptBytesBase64", "appliedResultDigest");
  private static final Set<String> REQUEST_FIELDS =
      Set.of(
          "targetNamespace",
          "canonicalTenantId",
          "canonicalVersionId",
          "intakeRequestId",
          "publicationFence",
          "publicationRequestId",
          "requestDigest",
          "versionStateEpoch",
          "publishWorkflowId",
          "appliedCommitId",
          "contentDigest",
          "digestSchemaVersion",
          "worldAffectedTuplesDigest");
  private static final ObjectMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private static final RecentlyDecoded<RecentlyDecoded.Bytes, WorldPublishedStartLocationEvidence>
      RECENT = RecentlyDecoded.ofBytes();
  private static final RecentlyDecoded<WorldPublishedStartLocationEvidence, byte[]>
      RECENT_CANONICAL_BYTES = new RecentlyDecoded<>((evidence, canonical) -> canonical.length);

  public WorldPublishedStartLocationEvidence {
    Objects.requireNonNull(request, "request");
    selectorReceiptBytes = bytes(selectorReceiptBytes, "selectorReceiptBytes");
    Request.requirePrefixedSha256(appliedResultDigest, "appliedResultDigest");
    var receipt = WorldDraftStartLocationEvidence.fromStored(selectorReceiptBytes);
    if (!receipt.targetNamespace().equals(request.targetNamespace())
        || !receipt.commitId().toString().equals(request.appliedCommitId())
        || !receipt.startLocation().tenantId().equals(request.canonicalTenantId())
        || !receipt.startLocation().versionId().equals(request.canonicalVersionId())) {
      throw new IllegalArgumentException(
          "Published World selector receipt differs from selected APPLIED commit");
    }
  }

  /** Checks World's complete original bytes against the selection and each other. */
  public static WorldPublishedStartLocationEvidence fromOwnerBytes(
      Request request,
      byte[] selectorReceiptBytes,
      byte[] originalAccountBindingBytes,
      byte[] appliedResultBytes) {
    Objects.requireNonNull(request, "request");
    requireRelation(
        request,
        bytes(selectorReceiptBytes, "selectorReceiptBytes"),
        bytes(originalAccountBindingBytes, "originalAccountBindingBytes"),
        bytes(appliedResultBytes, "appliedResultBytes"));
    return new WorldPublishedStartLocationEvidence(
        request, selectorReceiptBytes, prefixedSha256(appliedResultBytes));
  }

  /** The original start-location receipt, which names the Account binding, draft and graph. */
  public WorldDraftStartLocationEvidence selectorReceipt() {
    return WorldDraftStartLocationEvidence.fromStored(selectorReceiptBytes);
  }

  @Override
  public byte[] selectorReceiptBytes() {
    return selectorReceiptBytes.clone();
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) return true;
    if (!(other instanceof WorldPublishedStartLocationEvidence that)) return false;
    return request.equals(that.request)
        && Arrays.equals(selectorReceiptBytes, that.selectorReceiptBytes)
        && appliedResultDigest.equals(that.appliedResultDigest);
  }

  @Override
  public int hashCode() {
    return 31 * Objects.hash(request, appliedResultDigest) + Arrays.hashCode(selectorReceiptBytes);
  }

  /** Canonical, closed durable representation; this encoding does not authenticate World. */
  public byte[] canonicalBytes() {
    return RECENT_CANONICAL_BYTES.get(this, this::encode).clone();
  }

  private byte[] encode() {
    Map<String, Object> value = new LinkedHashMap<>();
    value.put("schema", SCHEMA);
    value.put("request", requestJson(request));
    value.put(
        "selectorReceiptBytesBase64", Base64.getEncoder().encodeToString(selectorReceiptBytes));
    value.put("appliedResultDigest", appliedResultDigest);
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (IOException impossible) {
      throw new IllegalStateException(
          "World published selector evidence cannot be encoded", impossible);
    }
  }

  /**
   * Decodes and validates retained bytes, but does not establish authenticated producer provenance.
   */
  public static WorldPublishedStartLocationEvidence fromStored(byte[] stored) {
    Objects.requireNonNull(stored, "stored");
    return RecentlyDecoded.bytes(RECENT, stored, () -> decodeStored(stored));
  }

  private static WorldPublishedStartLocationEvidence decodeStored(byte[] stored) {
    try {
      JsonNode root = JSON.readTree(stored);
      requireFields(root, EVIDENCE_FIELDS, "published World selector evidence");
      if (!SCHEMA.equals(text(root, "schema"))) {
        throw new IllegalArgumentException("Unsupported published World selector evidence schema");
      }
      var evidence =
          new WorldPublishedStartLocationEvidence(
              parseRequest(root.get("request")),
              base64(root, "selectorReceiptBytesBase64"),
              text(root, "appliedResultDigest"));
      if (!Arrays.equals(stored, evidence.canonicalBytes())) {
        throw new IllegalArgumentException("Published World selector evidence is not canonical");
      }
      return evidence;
    } catch (tools.jackson.core.JacksonException invalid) {
      throw new IllegalArgumentException("Published World selector evidence is invalid", invalid);
    }
  }

  private static void requireRelation(
      Request request, byte[] receiptBytes, byte[] accountBytes, byte[] appliedBytes) {
    var account = DraftAuthorizationFenceBinding.fromStored(accountBytes);
    if (!request.canonicalTenantId().equals(account.tenantId())
        || !request.canonicalVersionId().equals(account.versionId())
        || !request.appliedCommitId().equals(account.commitId().toString())) {
      throw new IllegalArgumentException(
          "Published World selection differs from original Account binding");
    }

    DraftCommitBinding draft =
        DraftCommitBinding.fromStored(
            new String(account.gameDesignBinding(), StandardCharsets.UTF_8), account.inputDigest());
    if (!Arrays.equals(draft.canonicalBytes(), account.normalizedInput())
        || !draft.requestId().equals(account.requestId())
        || !draft.commitId().equals(account.commitId())
        || !draft.target().canonicalTenantId().equals(request.canonicalTenantId())
        || !draft.target().canonicalVersionId().equals(request.canonicalVersionId())) {
      throw new IllegalArgumentException(
          "Published World selection differs from original Draft binding");
    }
    if (!request.worldAffectedTuplesDigest().equals(OwnedAffectedTuple.digest(draft))) {
      throw new IllegalArgumentException(
          "Published World selection changed the complete World affected set");
    }

    var terminalRequest =
        WorldDraftTerminalReadEvidence.Request.create(request.targetNamespace(), accountBytes);
    var terminalReadback =
        new DraftAuthorizationFenceBinding.OwnerReadback(
            Owner.WORLD,
            Outcome.COMMITTED,
            account.operationId(),
            account.commitId(),
            account.fenceId(),
            account.inputDigest(),
            accountBytes,
            appliedBytes);
    WorldDraftTerminalReadEvidence terminalEvidence =
        new WorldDraftTerminalReadEvidence(
            terminalRequest, java.util.Optional.of(terminalReadback));
    if (!request.intakeRequestId().equals(terminalEvidence.appliedIntakeRequestId())) {
      throw new IllegalArgumentException(
          "Published World selection differs from the original APPLIED intake request");
    }
    JsonNode applied = readApplied(appliedBytes);
    byte[] resultReceipt = base64(applied, "startLocationReceiptBase64");
    if (!Arrays.equals(receiptBytes, resultReceipt)) {
      throw new IllegalArgumentException(
          "Published World selector differs from original APPLIED receipt");
    }
    WorldDraftStartLocationEvidence receipt =
        WorldDraftStartLocationEvidence.fromStored(receiptBytes);
    if (!receipt.targetNamespace().equals(request.targetNamespace())
        || !receipt.operationId().equals(account.operationId())
        || !receipt.requestId().equals(account.requestId())
        || !receipt.commitId().equals(account.commitId())
        || !receipt.authorizationFenceId().equals(account.fenceId())
        || !receipt.accountBindingDigest().equals(prefixedSha256(accountBytes))
        || !receipt.bindingDigest().equals(draft.digest())
        || !receipt.startLocation().tenantId().equals(request.canonicalTenantId())
        || !receipt.startLocation().versionId().equals(request.canonicalVersionId())
        || !receipt.graphDigest().equals(text(applied, "graphDigest"))) {
      throw new IllegalArgumentException(
          "Published World selector receipt differs from selected APPLIED commit");
    }
  }

  private static JsonNode readApplied(byte[] bytes) {
    try {
      String json =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
              .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
              .decode(java.nio.ByteBuffer.wrap(bytes))
              .toString();
      return JSON.readTree(json);
    } catch (IOException | tools.jackson.core.JacksonException invalid) {
      throw new IllegalArgumentException("World APPLIED result is invalid", invalid);
    }
  }

  private static String prefixedSha256(byte[] bytes) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static Request parseRequest(JsonNode node) {
    requireFields(node, REQUEST_FIELDS, "published World selector request");
    return new Request(
            text(node, "targetNamespace"),
            parseUuid(text(node, "canonicalTenantId"), "canonicalTenantId"),
            parseUuid(text(node, "canonicalVersionId"), "canonicalVersionId"),
            parseUuid(text(node, "intakeRequestId"), "intakeRequestId"),
            parseUuid(text(node, "publicationFence"), "publicationFence"),
            text(node, "publicationRequestId"),
            text(node, "requestDigest"),
            positiveLong(text(node, "versionStateEpoch"), "versionStateEpoch"),
            text(node, "publishWorkflowId"),
            text(node, "appliedCommitId"),
            text(node, "contentDigest"),
            intValue(node, "digestSchemaVersion"),
            text(node, "worldAffectedTuplesDigest"));
  }

  private static Map<String, Object> requestJson(Request request) {
    Map<String, Object> value = new LinkedHashMap<>();
    value.put("targetNamespace", request.targetNamespace());
    value.put("canonicalTenantId", request.canonicalTenantId().toString());
    value.put("canonicalVersionId", request.canonicalVersionId().toString());
    value.put("intakeRequestId", request.intakeRequestId().toString());
    value.put("publicationFence", request.publicationFence().toString());
    value.put("publicationRequestId", request.publicationRequestId());
    value.put("requestDigest", request.requestDigest());
    value.put("versionStateEpoch", Long.toString(request.versionStateEpoch()));
    value.put("publishWorkflowId", request.publishWorkflowId());
    value.put("appliedCommitId", request.appliedCommitId());
    value.put("contentDigest", request.contentDigest());
    value.put("digestSchemaVersion", request.digestSchemaVersion());
    value.put("worldAffectedTuplesDigest", request.worldAffectedTuplesDigest());
    return value;
  }

  private static byte[] base64(JsonNode node, String field) {
    try {
      return Base64.getDecoder().decode(text(node, field));
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("Invalid base64 field " + field, invalid);
    }
  }

  private static byte[] bytes(byte[] value, String name) {
    if (value == null || value.length == 0) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value.clone();
  }

  private static String text(JsonNode object, String field) {
    JsonNode value = object == null ? null : object.get(field);
    if (value == null || !value.isTextual() || value.textValue().isBlank()) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value.textValue();
  }

  private static long positiveLong(String value, String field) {
    if (value == null || !value.matches("[1-9][0-9]*")) {
      throw new IllegalArgumentException(field + " must be canonical positive decimal");
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException invalid) {
      throw new IllegalArgumentException(field + " exceeds the supported integer range", invalid);
    }
  }

  private static int intValue(JsonNode object, String field) {
    JsonNode value = object.get(field);
    if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
      throw new IllegalArgumentException(field + " must be an integer");
    }
    return value.intValue();
  }

  private static UUID parseUuid(String value, String label) {
    UUID parsed;
    try {
      parsed = UUID.fromString(value);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException(label + " must be a canonical UUID", invalid);
    }
    if (!parsed.toString().equals(value) || parsed.equals(new UUID(0L, 0L))) {
      throw new IllegalArgumentException(label + " must be a canonical non-nil UUID");
    }
    return parsed;
  }

  private static void requireFields(JsonNode object, Set<String> fields, String label) {
    if (object == null || !object.isObject()) {
      throw new IllegalArgumentException(label + " must be an object");
    }
    Set<String> actual = new java.util.HashSet<>();
    object.propertyNames().forEach(actual::add);
    if (!actual.equals(fields)) {
      throw new IllegalArgumentException(label + " has missing or unsupported fields");
    }
  }

  /** Exact transport-neutral immutable selection input. */
  public record Request(
      String targetNamespace,
      UUID canonicalTenantId,
      UUID canonicalVersionId,
      UUID intakeRequestId,
      UUID publicationFence,
      String publicationRequestId,
      String requestDigest,
      long versionStateEpoch,
      String publishWorkflowId,
      String appliedCommitId,
      String contentDigest,
      int digestSchemaVersion,
      String worldAffectedTuplesDigest) {
    public static final int SCHEMA_VERSION = 2;

    /** Names the complete affected set by its digest. */
    public Request(
        String targetNamespace,
        UUID canonicalTenantId,
        UUID canonicalVersionId,
        UUID intakeRequestId,
        UUID publicationFence,
        String publicationRequestId,
        String requestDigest,
        long versionStateEpoch,
        String publishWorkflowId,
        String appliedCommitId,
        String contentDigest,
        int digestSchemaVersion,
        List<OwnedAffectedTuple> worldAffectedTuples) {
      this(
          targetNamespace,
          canonicalTenantId,
          canonicalVersionId,
          intakeRequestId,
          publicationFence,
          publicationRequestId,
          requestDigest,
          versionStateEpoch,
          publishWorkflowId,
          appliedCommitId,
          contentDigest,
          digestSchemaVersion,
          OwnedAffectedTuple.digest(worldAffectedTuples));
    }

    public Request {
      if (!GrpcPeerIdentity.isValidNamespace(targetNamespace)) {
        throw new IllegalArgumentException("Canonical World workload namespace is required");
      }
      requireUuid(canonicalTenantId, "canonicalTenantId");
      requireUuid(canonicalVersionId, "canonicalVersionId");
      requireUuid(intakeRequestId, "intakeRequestId");
      requireUuid(publicationFence, "publicationFence");
      requireText(publicationRequestId, "publicationRequestId");
      requireSha256(requestDigest, "requestDigest");
      if (versionStateEpoch <= 0)
        throw new IllegalArgumentException("versionStateEpoch must be positive");
      requireText(publishWorkflowId, "publishWorkflowId");
      requireText(appliedCommitId, "appliedCommitId");
      requireSha256(contentDigest, "contentDigest");
      if (digestSchemaVersion != 2 && digestSchemaVersion != 3 && digestSchemaVersion != 4) {
        throw new IllegalArgumentException("Unsupported World digest schema version");
      }
      requirePrefixedSha256(worldAffectedTuplesDigest, "worldAffectedTuplesDigest");
    }

    private static void requireUuid(UUID value, String name) {
      if (value == null || value.equals(new UUID(0L, 0L))) {
        throw new IllegalArgumentException(name + " must be a non-nil UUID");
      }
    }

    private static void requireText(String value, String name) {
      if (value == null || value.isBlank())
        throw new IllegalArgumentException(name + " is required");
    }

    private static void requirePrefixedSha256(String value, String name) {
      if (value == null || !value.matches("sha256:[0-9a-f]{64}")) {
        throw new IllegalArgumentException(name + " must be a canonical SHA-256 digest");
      }
    }

    private static void requireSha256(String value, String name) {
      if (value == null || !value.matches("[0-9a-f]{64}")) {
        throw new IllegalArgumentException(name + " must be 64 lowercase hexadecimal digits");
      }
    }
  }

  public record OwnedAffectedTuple(
      String owner,
      String aggregateType,
      String aggregateId,
      String scopeType,
      String scopeId,
      String expectedEpoch) {
    public OwnedAffectedTuple {
      if (!"WORLD_MANAGEMENT".equals(owner)) {
        throw new IllegalArgumentException("Published selector tuples must name WORLD_MANAGEMENT");
      }
      requireTupleText(aggregateType, "aggregateType");
      requireTupleText(aggregateId, "aggregateId");
      Objects.requireNonNull(scopeType, "scopeType");
      Objects.requireNonNull(scopeId, "scopeId");
      if (scopeType.isEmpty() != scopeId.isEmpty()) {
        throw new IllegalArgumentException("scopeType and scopeId must both be present or absent");
      }
      if ((aggregateType + aggregateId + scopeType + scopeId).matches("(?s).*[\\t\\n].*")) {
        throw new IllegalArgumentException("World affected tuple contains a separator");
      }
      if (expectedEpoch == null || !expectedEpoch.matches("0|[1-9][0-9]*")) {
        throw new IllegalArgumentException("expectedEpoch must be canonical non-negative decimal");
      }
    }

    /** A complete affected set is never empty. */
    public static boolean namesAny(String digest) {
      return !digest(List.of()).equals(digest);
    }

    /** The digest of every World unit that this commit affects. */
    public static String digest(DraftCommitBinding commit) {
      return digest(
          commit.affectedUnits(DraftCommitBinding.Owner.WORLD_MANAGEMENT).stream()
              .map(unit ->
                  new OwnedAffectedTuple(
                      unit.owner().name(),
                      unit.aggregateType(),
                      unit.aggregateId(),
                      unit.scopeType(),
                      unit.scopeId(),
                      unit.expectedEpoch()))
              .toList());
    }

    /**
     * One line per tuple in order, its fields separated by tabs. SQL calculates the same digest, so
     * neither separator may be in a field.
     */
    static String digest(List<OwnedAffectedTuple> tuples) {
      Objects.requireNonNull(tuples, "worldAffectedTuples");
      List<String> lines =
          tuples.stream()
              .map(tuple ->
                  String.join(
                      "\t",
                      tuple.owner,
                      tuple.aggregateType,
                      tuple.aggregateId,
                      tuple.scopeType,
                      tuple.scopeId,
                      tuple.expectedEpoch))
              .sorted()
              .toList();
      if (lines.stream().distinct().count() != lines.size()) {
        throw new IllegalArgumentException("duplicate World affected tuple");
      }
      return prefixedSha256(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
    }

    private static void requireTupleText(String value, String name) {
      if (value == null || value.isBlank())
        throw new IllegalArgumentException(name + " is required");
    }
  }
}
