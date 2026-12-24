package net.firedevops.firemud.common.world;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Closed {@code firemud-first-walk-issuer-cohort/v1}: what the install tool observed about Game
 * Session and its Redis members when it registered the first-walk installation.
 *
 * <p>The cohort is unsigned. World's current, unrevoked registration is its only authority. Values
 * that Game Session cannot see for itself (configuration, ACL, append-only file and volumes) were
 * observed at registration and are not live. The layout is fixed in source, not configurable.
 */
public final class WorldFirstWalkIssuerCohort {
  public static final String SCHEMA = "firemud-first-walk-issuer-cohort/v1";
  public static final String ISSUER = "firemud-account-service";
  public static final String LAYOUT_SCHEMA = "firemud-first-walk-issuer-layout/v1";
  public static final int LAYOUT_VERSION = 1;
  public static final int PARTITION_COUNT = 1;
  public static final int PARTITION_CAPACITY = 128;
  public static final String PARTITION_MAPPING = "bindingRef/v1;sha256-u256-mod/v1";
  public static final int MAX_CANONICAL_BYTES = 16 * 1024;

  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final Pattern BARE_SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern CONTAINER_ID = Pattern.compile("containerd://[0-9a-f]{64}");
  private static final Pattern RUN_ID = Pattern.compile("[0-9a-f]{40}");
  private static final Pattern VERSION = Pattern.compile("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}");
  private static final Pattern BUILD_ID = Pattern.compile("[0-9a-f]{1,64}");
  private static final Pattern DIRECTORY = Pattern.compile("[0-9]{1,20}:[0-9]{1,20}");
  private static final Pattern OWNED_DIRECTORY =
      Pattern.compile("[0-9]{1,20}:[0-9]{1,20}:[0-9]{1,10}:[0-9]{1,10}:[0-7]{3,4}");

  private static final Set<String> ROOT =
      Set.of(
          "schema",
          "issuerId",
          "scope",
          "layout",
          "gameSession",
          "installedScript",
          "installedInitialScript",
          "legacyOwnerEvidenceDigests",
          "redis",
          "sourceObservationDigest");
  private static final Set<String> CACHE =
      Set.of(
          "containerId",
          "deploymentUid",
          "imageDigest",
          "nodePathIdentity",
          "nodeUid",
          "podUid",
          "pvUid",
          "pvcUid",
          "role",
          "runId",
          "tlsCaDigest",
          "tlsPeerDigest");
  private static final Set<String> COORDINATION =
      java.util.stream.Stream.concat(
              CACHE.stream(),
              java.util.stream.Stream.of(
                  "aclDigest",
                  "aofDigest",
                  "aofDirectoryIdentity",
                  "configDigest",
                  "coordOpsRoAclDigest",
                  "deploymentGeneration",
                  "redisBuildId",
                  "redisVersion",
                  "storageDirectoryIdentity"))
          .collect(java.util.stream.Collectors.toUnmodifiableSet());

  private WorldFirstWalkIssuerCohort() {}

  /**
   * Strictly decodes canonical cohort bytes. Any unknown, missing or noncanonical value refuses.
   */
  public static JsonNode parse(byte[] canonicalBytes) {
    if (canonicalBytes == null
        || canonicalBytes.length == 0
        || canonicalBytes.length > MAX_CANONICAL_BYTES) throw invalid("cohort size");
    final JsonNode root;
    try {
      String text =
          StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(canonicalBytes)).toString();
      root = JSON.readTree(text);
      if (!Arrays.equals(canonicalBytes, Rfc8785CanonicalJson.canonicalizeUtf8(text))) {
        throw invalid("canonical cohort bytes");
      }
    } catch (JacksonException | IOException malformed) {
      throw invalid("cohort bytes");
    }
    requireExact(root);
    return root;
  }

  /** Canonical bytes of a cohort object that was embedded in a larger strict document. */
  public static byte[] canonicalBytes(JsonNode cohort) {
    try {
      byte[] bytes = Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(cohort));
      parse(bytes);
      return bytes;
    } catch (IOException malformed) {
      throw invalid("cohort bytes");
    }
  }

  /** The fixed layout object. The install tool copies it; nothing may choose another one. */
  public static ObjectNode fixedLayout() {
    return JSON.createObjectNode()
        .put("schema", LAYOUT_SCHEMA)
        .put("layoutVersion", LAYOUT_VERSION)
        .put("partitionCount", PARTITION_COUNT)
        .put("partitionCapacity", PARTITION_CAPACITY)
        .put("partitionMapping", PARTITION_MAPPING);
  }

  /** Refuses a cohort observed in another cluster, namespace or installation generation. */
  public static void requireScope(JsonNode cohort, Identity identity) {
    var scope = cohort.get("scope");
    if (!identity.clusterUid().toString().equals(scope.get("clusterUid").textValue())
        || !identity.namespaceUid().toString().equals(scope.get("namespaceUid").textValue())
        || !identity.generation().equals(scope.get("generation").textValue())) {
      throw invalid("cohort scope");
    }
  }

  private static void requireExact(JsonNode root) {
    fields(root, ROOT);
    equal(root, "schema", SCHEMA);
    equal(root, "issuerId", ISSUER);
    var scope = root.get("scope");
    fields(scope, Set.of("clusterUid", "generation", "namespace", "namespaceUid"));
    equal(scope, "namespace", FirstWalkInstanceSourceCodec.NAMESPACE);
    uuid(scope, "clusterUid");
    uuid(scope, "namespaceUid");
    FirstWalkInstanceSourceCodec.requireGeneration(text(scope, "generation"));
    // Integral node types can differ by width, so compare each fixed layout value explicitly.
    var layout = root.get("layout");
    fields(layout, fixedLayout().propertyNames());
    equal(layout, "schema", LAYOUT_SCHEMA);
    equal(layout, "partitionMapping", PARTITION_MAPPING);
    equal(layout, "layoutVersion", LAYOUT_VERSION);
    equal(layout, "partitionCount", PARTITION_COUNT);
    equal(layout, "partitionCapacity", PARTITION_CAPACITY);
    var gameSession = root.get("gameSession");
    fields(gameSession, Set.of("containerId", "deploymentUid", "imageDigest", "podUid"));
    matches(gameSession, "containerId", CONTAINER_ID);
    uuid(gameSession, "deploymentUid");
    uuid(gameSession, "podUid");
    digest(gameSession, "imageDigest");
    for (String name : List.of("installedScript", "installedInitialScript")) {
      var script = root.get(name);
      fields(script, Set.of("descriptorSha256", "scriptSha256"));
      matches(script, "descriptorSha256", BARE_SHA256);
      matches(script, "scriptSha256", BARE_SHA256);
    }
    digest(root, "sourceObservationDigest");
    var legacy = root.get("legacyOwnerEvidenceDigests");
    if (legacy == null || !legacy.isArray() || legacy.isEmpty() || legacy.size() > 16) {
      throw invalid("legacy owner evidence");
    }
    var distinctLegacy = new HashSet<String>();
    legacy.forEach(value -> {
      if (!value.isTextual()
          || !distinctLegacy.add(FirstWalkInstanceSourceCodec.requireDigest(value.textValue()))) {
        throw invalid("legacy owner evidence");
      }
    });
    var redis = root.get("redis");
    fields(redis, Set.of("redis-cache", "redis-coord", "redis-coord-replica"));
    member(redis.get("redis-cache"), "CACHE");
    member(redis.get("redis-coord"), "PRIMARY");
    member(redis.get("redis-coord-replica"), "REPLICA");
    // Three members and Game Session are separate processes on separate volumes.
    distinct(redis, "deploymentUid", text(gameSession, "deploymentUid"));
    distinct(redis, "podUid", text(gameSession, "podUid"));
    distinct(redis, "containerId", text(gameSession, "containerId"));
    distinct(redis, "runId", null);
    distinct(redis, "pvUid", null);
    distinct(redis, "pvcUid", null);
  }

  private static void member(JsonNode member, String role) {
    boolean cache = "CACHE".equals(role);
    fields(member, cache ? CACHE : COORDINATION);
    equal(member, "role", role);
    for (String field : List.of("deploymentUid", "nodeUid", "podUid", "pvUid", "pvcUid")) {
      uuid(member, field);
    }
    for (String field : List.of("imageDigest", "tlsCaDigest", "tlsPeerDigest")) {
      digest(member, field);
    }
    matches(member, "containerId", CONTAINER_ID);
    matches(member, "runId", RUN_ID);
    if (cache) {
      matches(member, "nodePathIdentity", DIRECTORY);
      return;
    }
    matches(member, "nodePathIdentity", OWNED_DIRECTORY);
    for (String field : List.of("aclDigest", "aofDigest", "configDigest", "coordOpsRoAclDigest")) {
      digest(member, field);
    }
    matches(member, "aofDirectoryIdentity", DIRECTORY);
    matches(member, "storageDirectoryIdentity", DIRECTORY);
    matches(member, "redisBuildId", BUILD_ID);
    matches(member, "redisVersion", VERSION);
    var generation = member.get("deploymentGeneration");
    if (!generation.isIntegralNumber()
        || !generation.canConvertToLong()
        || generation.longValue() <= 0) throw invalid("deploymentGeneration");
  }

  private static void distinct(JsonNode redis, String field, String other) {
    var values = new HashSet<String>();
    if (other != null) values.add(other);
    redis.forEach(member -> {
      if (!values.add(text(member, field))) throw invalid("distinct " + field);
    });
  }

  private static void fields(JsonNode node, java.util.Collection<String> expected) {
    if (node == null
        || !node.isObject()
        || node.size() != expected.size()
        || !expected.containsAll(node.propertyNames())) throw invalid("closed fields");
  }

  private static String text(JsonNode node, String field) {
    var value = node.get(field);
    if (value == null || !value.isTextual()) throw invalid(field);
    return value.textValue();
  }

  private static void equal(JsonNode node, String field, String expected) {
    if (!expected.equals(text(node, field))) throw invalid(field);
  }

  private static void equal(JsonNode node, String field, int expected) {
    var value = node.get(field);
    if (value == null || !value.isIntegralNumber() || value.longValue() != expected) {
      throw invalid(field);
    }
  }

  private static void matches(JsonNode node, String field, Pattern pattern) {
    if (!pattern.matcher(text(node, field)).matches()) throw invalid(field);
  }

  private static void uuid(JsonNode node, String field) {
    FirstWalkInstanceSourceCodec.uuid(text(node, field));
  }

  private static void digest(JsonNode node, String field) {
    FirstWalkInstanceSourceCodec.requireDigest(text(node, field));
  }

  private static IllegalArgumentException invalid(String what) {
    return new IllegalArgumentException("Exact first-walk issuer cohort required: " + what);
  }
}
