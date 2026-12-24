package net.firedevops.firemud.common.firstwalk;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The one authored world this installation serves, written by the installer from the committed
 * initial Draft receipt. It only narrows what an owner accepts and grants nothing.
 */
public record FirstWalkAuthoredTarget(
    UUID clusterUid,
    UUID namespaceUid,
    String generation,
    UUID tenantId,
    UUID versionId,
    long gameDesignVersionRowId,
    String tenantSlug,
    String worldSlug,
    String realmSlug,
    UUID sourceOperationId,
    String sourceEvidenceDigest,
    String initialReceiptDigest) {
  public static final String SCHEMA = "firemud-first-walk-authored-target/v2";
  static final int MAX_BYTES = 16 * 1024;
  private static final Pattern SLUG = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
  private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern GENERATION =
      Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
  private static final Set<String> FIELDS =
      Set.of(
          "schema",
          "namespace",
          "clusterUid",
          "namespaceUid",
          "generation",
          "tenantId",
          "versionId",
          "gameDesignVersionRowId",
          "tenantSlug",
          "worldSlug",
          "realmSlug",
          "sourceOperationId",
          "sourceEvidenceDigest",
          "initialReceiptDigest");
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  /** Parses the exact mounted bytes, whose digest the Deployment pins separately. */
  static FirstWalkAuthoredTarget parse(byte[] raw, String expectedSha256) {
    if (raw == null || raw.length == 0 || raw.length > MAX_BYTES) throw invalid("size");
    if (expectedSha256 == null
        || !SHA256.matcher(expectedSha256).matches()
        || !MessageDigest.isEqual(HexFormat.of().parseHex(expectedSha256), sha256(raw))) {
      throw invalid("digest");
    }
    for (byte value : raw) if (value < 32 || value == 127) throw invalid("encoding");
    final JsonNode root;
    try {
      root = JSON.readTree(raw);
    } catch (JacksonException malformed) {
      throw invalid("JSON");
    }
    if (root == null || !root.isObject() || !new HashSet<>(root.propertyNames()).equals(FIELDS)) {
      throw invalid("fields");
    }
    if (!SCHEMA.equals(text(root, "schema", 64))) throw invalid("schema");
    if (!FirstWalkWorkload.NAMESPACE.equals(text(root, "namespace", 63))) {
      throw invalid("namespace");
    }
    var row = root.get("gameDesignVersionRowId");
    if (!row.isIntegralNumber() || !row.canConvertToLong() || row.longValue() <= 0) {
      throw invalid("gameDesignVersionRowId");
    }
    return new FirstWalkAuthoredTarget(
        uuid(root, "clusterUid"),
        uuid(root, "namespaceUid"),
        matching(root, "generation", 63, GENERATION),
        uuid(root, "tenantId"),
        uuid(root, "versionId"),
        row.longValue(),
        matching(root, "tenantSlug", 120, SLUG),
        matching(root, "worldSlug", 64, SLUG),
        matching(root, "realmSlug", 64, SLUG),
        uuid(root, "sourceOperationId"),
        matching(root, "sourceEvidenceDigest", 71, DIGEST),
        matching(root, "initialReceiptDigest", 71, DIGEST));
  }

  private static String text(JsonNode root, String field, int maximum) {
    var value = root.get(field);
    if (value == null || !value.isString()) throw invalid(field);
    var text = value.stringValue();
    if (text.isEmpty() || text.length() > maximum) throw invalid(field);
    return text;
  }

  private static String matching(JsonNode root, String field, int maximum, Pattern pattern) {
    var value = text(root, field, maximum);
    if (!pattern.matcher(value).matches()) throw invalid(field);
    return value;
  }

  private static UUID uuid(JsonNode root, String field) {
    return FirstWalkWorkload.uuid(text(root, field, 36), field);
  }

  private static byte[] sha256(byte[] raw) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(raw);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static IllegalStateException invalid(String what) {
    return new IllegalStateException("First-walk authored target has an invalid " + what);
  }
}
