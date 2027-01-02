package net.firedevops.firemud.common.publication;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.authoring.WorldHelpTopics;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.WorldPublishedStartLocationEvidence.OwnedAffectedTuple;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Immutable exact selection of an existing synchronized authored Draft for full-version
 * publication. This is retained selection evidence, not authorization, owner freeze, or release
 * evidence.
 */
public final class AuthoredDraftPublishSelectionBinding {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SCHEMA_VERSION = "2";
  private static final UUID NIL_UUID = new UUID(0L, 0L);

  private static final int MAX_REMEMBERED_LENGTH = 1024 * 1024;
  private static final RecentlyDecoded<Stored, AuthoredDraftPublishSelectionBinding> RECENT =
      new RecentlyDecoded<>((stored, binding) -> stored.json().length());

  private record Stored(String json, String digest) {}

  /** The owners' result vector grows with the commit, so only its digest is kept. */
  private record StoredFence(
      UUID requestId,
      UUID commitId,
      String inputDigest,
      String resultVectorDigest,
      String createdAt) {
    private StoredFence {
      requireDigest(resultVectorDigest, "resultVectorDigest");
      if (!OffsetDateTime.parse(createdAt).toInstant().toString().equals(createdAt)) {
        throw new IllegalArgumentException("createdAt must be a canonical instant");
      }
    }
  }

  private final PublishIntent intent;
  private final TargetProof target;
  private final DraftCommitBinding.Reference selectedCommit;
  private final String worldAffectedTuplesDigest;
  private final String helpTopicsDigest;
  private final UUID fenceRequestId;
  private final UUID fenceCommitId;
  private final String fenceInputDigest;
  private final String fenceResultVectorDigest;
  private final String fenceCreatedAt;
  private final String canonicalJson;
  private final byte[] canonicalBytes;
  private final String digest;

  private AuthoredDraftPublishSelectionBinding(
      PublishIntent intent,
      TargetProof target,
      String worldAffectedTuplesDigest,
      String helpTopicsDigest,
      StoredFence fence) {
    this.intent = Objects.requireNonNull(intent, "intent");
    this.target = Objects.requireNonNull(target, "target");
    requireDigest(worldAffectedTuplesDigest, "worldAffectedTuplesDigest");
    this.worldAffectedTuplesDigest = worldAffectedTuplesDigest;
    requireDigest(helpTopicsDigest, "helpTopicsDigest");
    this.helpTopicsDigest = helpTopicsDigest;
    Objects.requireNonNull(fence, "fence");
    // The intent already names the commit, so the stored selection does not repeat it.
    selectedCommit =
        new DraftCommitBinding.Reference(
            target,
            intent.selectedCommitRequestId(),
            intent.selectedCommitId(),
            intent.selectedCommitDigest());
    if (!intent.canonicalTenantId().equals(target.canonicalTenantId())
        || !intent.canonicalVersionId().equals(target.canonicalVersionId())
        || !intent.selectedCommitRequestId().equals(fence.requestId())
        || !intent.selectedCommitId().equals(fence.commitId())
        || !intent.selectedCommitDigest().equals(fence.inputDigest())) {
      throw new IllegalArgumentException(
          "Authored Draft publication selection differs from its exact synchronized commit fence");
    }
    this.fenceRequestId = fence.requestId();
    this.fenceCommitId = fence.commitId();
    this.fenceInputDigest = fence.inputDigest();
    this.fenceResultVectorDigest = fence.resultVectorDigest();
    this.fenceCreatedAt = fence.createdAt();
    try {
      canonicalBytes =
          Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(toJsonObject()));
      canonicalJson = new String(canonicalBytes, StandardCharsets.UTF_8);
      digest = sha256(canonicalBytes);
    } catch (IOException exception) {
      throw new IllegalArgumentException(
          "Authored Draft publication selection could not be canonicalized", exception);
    }
  }

  /**
   * Constructs the exact retained value after the repository has independently verified the locked
   * Version, durable commit, owner result vector, and current visibility fence.
   */
  public static AuthoredDraftPublishSelectionBinding capture(
      PublishIntent intent, TargetProof target, DraftCommitBinding binding, VisibilityFence fence) {
    if (!target.equals(fence.target())) {
      throw new IllegalArgumentException("Synchronized commit fence belongs to another target");
    }
    requireCanonicalArray(fence.resultVectorJson());
    var selection =
        new AuthoredDraftPublishSelectionBinding(
            intent,
            target,
            OwnedAffectedTuple.digest(binding),
            WorldHelpTopics.of(binding).digest(),
            new StoredFence(
                fence.requestId(),
                fence.commitId(),
                fence.inputDigest(),
                sha256(fence.resultVectorJson().getBytes(StandardCharsets.UTF_8)),
                fence.createdAt().toInstant().toString()));
    if (!selection.selectedCommit.names(binding)) {
      throw new IllegalArgumentException(
          "Authored Draft publication intent names another synchronized commit");
    }
    return selection;
  }

  /** Reconstructs a retained selection and rejects malformed or noncanonical stored bytes. */
  public static AuthoredDraftPublishSelectionBinding fromStored(
      String storedJson, String storedDigest) {
    Objects.requireNonNull(storedJson, "storedJson");
    Objects.requireNonNull(storedDigest, "storedDigest");
    // Publication notes have no size limit, so a large selection is decoded every time.
    if (storedJson.length() > MAX_REMEMBERED_LENGTH) {
      return decodeStored(storedJson, storedDigest);
    }
    return RECENT.get(
        new Stored(storedJson, storedDigest), () -> decodeStored(storedJson, storedDigest));
  }

  private static AuthoredDraftPublishSelectionBinding decodeStored(
      String storedJson, String storedDigest) {
    try {
      JsonNode root = JSON.readTree(storedJson);
      if (root == null
          || !root.isObject()
          || !SCHEMA_VERSION.equals(requiredText(root, "schemaVersion"))) {
        throw new IllegalArgumentException("Unsupported authored Draft selection schema");
      }
      JsonNode intentNode = requiredObject(root, "intent");
      PublishIntent intent =
          new PublishIntent(
              UUID.fromString(requiredText(intentNode, "canonicalTenantId")),
              UUID.fromString(requiredText(intentNode, "canonicalVersionId")),
              requiredText(intentNode, "publishRequestId"),
              requiredText(intentNode, "expectedVersionStateEpoch"),
              requiredText(intentNode, "notes"),
              UUID.fromString(requiredText(intentNode, "selectedCommitRequestId")),
              UUID.fromString(requiredText(intentNode, "selectedCommitId")),
              requiredText(intentNode, "selectedCommitDigest"));
      JsonNode targetNode = requiredObject(root, "target");
      TargetProof target =
          new TargetProof(
              UUID.fromString(requiredText(targetNode, "canonicalTenantId")),
              UUID.fromString(requiredText(targetNode, "canonicalVersionId")),
              positiveLong(targetNode, "gameDesignVersionRowId"),
              requiredText(targetNode, "gameDesignVersionTenantKey"),
              positiveLong(targetNode, "sourceGameRowId"),
              requiredText(targetNode, "sourceGameTenantKey"),
              requiredText(targetNode, "sourceProvenanceKind"));
      JsonNode fenceNode = requiredObject(root, "synchronizedFence");
      var fence =
          new StoredFence(
              UUID.fromString(requiredText(fenceNode, "requestId")),
              UUID.fromString(requiredText(fenceNode, "commitId")),
              requiredText(fenceNode, "inputDigest"),
              requiredText(fenceNode, "resultVectorDigest"),
              requiredText(fenceNode, "createdAt"));
      AuthoredDraftPublishSelectionBinding selection =
          new AuthoredDraftPublishSelectionBinding(
              intent,
              target,
              requiredText(root, "worldAffectedTuplesDigest"),
              requiredText(root, "helpTopicsDigest"),
              fence);
      if (!selection.canonicalJson.equals(storedJson)
          || !selection.digest.equals(storedDigest)
          || !Arrays.equals(
              selection.canonicalBytes, storedJson.getBytes(StandardCharsets.UTF_8))) {
        throw new IllegalArgumentException(
            "Stored authored Draft publication selection is not exact canonical JSON");
      }
      return selection;
    } catch (RuntimeException exception) {
      throw new IllegalArgumentException("Stored authored Draft selection is corrupt", exception);
    }
  }

  public PublishIntent intent() {
    return intent;
  }

  public TargetProof target() {
    return target;
  }

  public DraftCommitBinding.Reference selectedCommit() {
    return selectedCommit;
  }

  /** Names every World unit the selected commit affects, so its owners need not carry the list. */
  public String worldAffectedTuplesDigest() {
    return worldAffectedTuplesDigest;
  }

  /** Names the published HELP topics, which are read apart from the publication. */
  public String helpTopicsDigest() {
    return helpTopicsDigest;
  }

  public UUID fenceRequestId() {
    return fenceRequestId;
  }

  public UUID fenceCommitId() {
    return fenceCommitId;
  }

  public String fenceInputDigest() {
    return fenceInputDigest;
  }

  public String fenceResultVectorDigest() {
    return fenceResultVectorDigest;
  }

  public String fenceCreatedAt() {
    return fenceCreatedAt;
  }

  public String canonicalJson() {
    return canonicalJson;
  }

  public byte[] canonicalBytes() {
    return canonicalBytes.clone();
  }

  public String digest() {
    return digest;
  }

  @Override
  public boolean equals(Object other) {
    return this == other
        || (other instanceof AuthoredDraftPublishSelectionBinding selection
            && digest.equals(selection.digest)
            && Arrays.equals(canonicalBytes, selection.canonicalBytes));
  }

  @Override
  public int hashCode() {
    return 31 * digest.hashCode() + Arrays.hashCode(canonicalBytes);
  }

  private Map<String, Object> toJsonObject() {
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("schemaVersion", SCHEMA_VERSION);
    root.put("intent", intentJson(intent));
    root.put("target", targetJson(target));
    root.put("worldAffectedTuplesDigest", worldAffectedTuplesDigest);
    root.put("helpTopicsDigest", helpTopicsDigest);
    Map<String, Object> fence = new LinkedHashMap<>();
    fence.put("requestId", fenceRequestId.toString());
    fence.put("commitId", fenceCommitId.toString());
    fence.put("inputDigest", fenceInputDigest);
    fence.put("resultVectorDigest", fenceResultVectorDigest);
    fence.put("createdAt", fenceCreatedAt);
    root.put("synchronizedFence", fence);
    return root;
  }

  private static Map<String, Object> intentJson(PublishIntent intent) {
    Map<String, Object> object = new LinkedHashMap<>();
    object.put("canonicalTenantId", intent.canonicalTenantId().toString());
    object.put("canonicalVersionId", intent.canonicalVersionId().toString());
    object.put("publishRequestId", intent.publishRequestId());
    object.put("expectedVersionStateEpoch", intent.expectedVersionStateEpoch());
    object.put("notes", intent.notes());
    object.put("selectedCommitRequestId", intent.selectedCommitRequestId().toString());
    object.put("selectedCommitId", intent.selectedCommitId().toString());
    object.put("selectedCommitDigest", intent.selectedCommitDigest());
    return object;
  }

  private static Map<String, Object> targetJson(TargetProof target) {
    Map<String, Object> object = new LinkedHashMap<>();
    object.put("canonicalTenantId", target.canonicalTenantId().toString());
    object.put("canonicalVersionId", target.canonicalVersionId().toString());
    object.put("gameDesignVersionRowId", Long.toString(target.gameDesignVersionRowId()));
    object.put("gameDesignVersionTenantKey", target.gameDesignVersionTenantKey());
    object.put("sourceGameRowId", Long.toString(target.sourceGameRowId()));
    object.put("sourceGameTenantKey", target.sourceGameTenantKey());
    object.put("sourceProvenanceKind", target.sourceProvenanceKind());
    return object;
  }

  private static JsonNode requiredObject(JsonNode object, String field) {
    JsonNode value = object == null ? null : object.get(field);
    if (value == null || !value.isObject()) {
      throw new IllegalArgumentException(
          "Stored authored Draft selection is missing object field " + field);
    }
    return value;
  }

  private static String requiredText(JsonNode object, String field) {
    JsonNode value = object == null ? null : object.get(field);
    if (value == null || !value.isTextual()) {
      throw new IllegalArgumentException(
          "Stored authored Draft selection is missing text field " + field);
    }
    return value.textValue();
  }

  private static long positiveLong(JsonNode object, String field) {
    String value = requiredText(object, field);
    try {
      long parsed = Long.parseLong(value);
      if (parsed <= 0 || !Long.toString(parsed).equals(value)) {
        throw new IllegalArgumentException(
            "Stored source row ID is not a positive canonical decimal");
      }
      return parsed;
    } catch (NumberFormatException exception) {
      throw new IllegalArgumentException(
          "Stored source row ID is outside the supported range", exception);
    }
  }

  private static void requireCanonicalArray(String storedJson) {
    try {
      JsonNode node = JSON.readTree(storedJson);
      if (node == null || !node.isArray()) {
        throw new IllegalArgumentException("Stored owner result vector is not an array");
      }
      byte[] canonical = Rfc8785CanonicalJson.canonicalizeUtf8(storedJson);
      if (!Arrays.equals(canonical, storedJson.getBytes(StandardCharsets.UTF_8))) {
        throw new IllegalArgumentException("Stored owner result vector is not canonical JSON");
      }
    } catch (IOException exception) {
      throw new IllegalArgumentException("Stored owner result vector is malformed JSON", exception);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return "sha256:"
          + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  /** Full caller-supplied intent for selecting one exact Draft commit to publish. */
  public record PublishIntent(
      UUID canonicalTenantId,
      UUID canonicalVersionId,
      String publishRequestId,
      String expectedVersionStateEpoch,
      String notes,
      UUID selectedCommitRequestId,
      UUID selectedCommitId,
      String selectedCommitDigest) {
    public PublishIntent {
      requireNonNil(canonicalTenantId, "canonicalTenantId");
      requireNonNil(canonicalVersionId, "canonicalVersionId");
      PublicationDigestRequestBinding.validatePublicationIdentity(
          canonicalTenantId.toString(), publishRequestId);
      requirePositiveCounter(expectedVersionStateEpoch, "expectedVersionStateEpoch");
      Objects.requireNonNull(notes, "notes");
      requireNonNil(selectedCommitRequestId, "selectedCommitRequestId");
      requireNonNil(selectedCommitId, "selectedCommitId");
      requireDigest(selectedCommitDigest, "selectedCommitDigest");
    }
  }

  private static void requirePositiveCounter(String value, String label) {
    Objects.requireNonNull(value, label);
    if (!value.matches("[1-9][0-9]*")) {
      throw new IllegalArgumentException(label + " must be a positive canonical decimal string");
    }
  }

  private static void requireDigest(String value, String label) {
    Objects.requireNonNull(value, label);
    if (!value.matches("sha256:[0-9a-f]{64}")) {
      throw new IllegalArgumentException(label + " must be a canonical SHA-256 digest");
    }
  }

  /**
   * Exact previously captured synchronized fence; its structure does not authenticate its owner.
   */
  public record VisibilityFence(
      TargetProof target,
      UUID requestId,
      UUID commitId,
      String inputDigest,
      String resultVectorJson,
      OffsetDateTime createdAt) {}

  private static void requireNonNil(UUID value, String label) {
    Objects.requireNonNull(value, label);
    if (NIL_UUID.equals(value)) {
      throw new IllegalArgumentException(label + " must be a canonical non-nil UUID");
    }
  }
}
