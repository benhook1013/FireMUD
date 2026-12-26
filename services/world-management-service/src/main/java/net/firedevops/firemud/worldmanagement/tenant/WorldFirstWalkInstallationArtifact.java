package net.firedevops.firemud.worldmanagement.tenant;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.publication.RecentlyDecoded;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.common.world.WorldFirstWalkIssuerCohort;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Closed {@code firemud-first-walk-installation/v1}: what the install tool observed in the
 * dedicated {@code playable-dev} namespace before the first realm opened.
 *
 * <p>Every known state family is listed exactly once. A family that takes part names its owner
 * evidence. A family that does not take part proves that its writer is off or absent, and that its
 * store is empty or, by its fixed gap name, unproven. An unlisted family or deployment refuses.
 * This is not the complete runtime inventory and never claims to be. Gateway and TCP proxy start
 * after the realm opens, so this artifact cannot name them.
 */
public final class WorldFirstWalkInstallationArtifact {
  public static final String SCHEMA = "firemud-first-walk-installation/v1";
  public static final String NAMESPACE = FirstWalkInstanceSourceCodec.NAMESPACE;
  public static final String ENVIRONMENT = "local-dev";
  public static final int MAX_BYTES = 64 * 1024;

  private static final String WORLD = "world-management-service";
  private static final Set<String> ROOT =
      Set.of(
          "schema",
          "artifactId",
          "installationId",
          "environment",
          "namespace",
          "namespaceUid",
          "clusterUid",
          "generation",
          "deployments",
          "families",
          "worldProcess",
          "issuerCohort");
  private static final Set<String> REQUIRED_DEPLOYMENTS =
      Set.of(
          "account-service",
          "automation-scripting-service",
          "entity-management-service",
          "game-design-service",
          "game-logic-service",
          "game-session-service",
          "postgres",
          "redis-cache",
          "redis-coord",
          "redis-coord-replica",
          WORLD);
  private static final Set<String> REQUIRED_FAMILIES =
      Set.of(
          "account-identity-tenant-capacity-admission",
          "automation-publication",
          "entity-roster-placement-read",
          "game-design-authored-source",
          "game-logic-canonical-look-move",
          "game-session-canonical-move",
          "game-session-realm-pointer-admission",
          "game-session-region-timeline-lease",
          "postgres-owner-storage",
          "redis-coordination-and-cache",
          "world-authored-topology-launch-location");

  /** Families that must not take part, with the only gap name each may record. */
  private static final Map<String, String> EXCLUDED_GAPS =
      Map.of(
          "asset-manifest-store", "ASSET_MANIFEST_STORE_UNPROVEN",
          "automation-runtime", "AUTOMATION_RUNTIME_STORE_UNPROVEN",
          "logging-admin", "LOGGING_ADMIN_STORE_UNPROVEN",
          "plugin-store", "PLUGIN_STORE_UNPROVEN",
          "recovery-controller", "RECOVERY_CONTROLLER_STORE_UNPROVEN",
          "social-guild", "SOCIAL_GUILD_STORE_UNPROVEN");

  /** Excluded families whose store sits in a participating owner, so it must be read as empty. */
  private static final Set<String> EXCLUDED_EMPTY =
      Set.of("actor-condition-expiry", "legacy-numeric-move-pickup-queue");

  /** Excluded families written only by one whole deployment, which may be absent or off. */
  private static final Map<String, String> WHOLE_WRITERS =
      Map.of(
          "asset-manifest-store", "minio",
          "logging-admin", "logging-admin-service",
          "recovery-controller", "recovery-controller-service",
          "social-guild", "social-groups-service");

  private static final Pattern IMAGE =
      Pattern.compile("[a-z0-9][a-z0-9./:_-]{0,254}@(sha256:[0-9a-f]{64})");
  private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
  private static final Pattern GENERATION = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
  private static final Pattern CONTAINER_ID = Pattern.compile("containerd://[0-9a-f]{64}");

  /** Every owner read selects the same registered artifact. */
  private static final RecentlyDecoded<RecentlyDecoded.Bytes, WorldFirstWalkInstallationArtifact>
      RECENT = RecentlyDecoded.ofBytes();

  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final byte[] exactBytes;
  private final String digest;
  private final UUID artifactId;
  private final UUID installationId;
  private final Installation installation;
  private final byte[] cohortBytes;

  private WorldFirstWalkInstallationArtifact(byte[] bytes, JsonNode root) {
    exactBytes = bytes;
    digest = FirstWalkIssuerCohortSourceCodec.digest(bytes);
    fields(root, ROOT);
    equal(root, "schema", SCHEMA);
    equal(root, "environment", ENVIRONMENT);
    equal(root, "namespace", NAMESPACE);
    artifactId = uuid(root, "artifactId");
    installationId = uuid(root, "installationId");
    if (artifactId.equals(installationId)) throw invalid("distinct artifact identity");
    var scope =
        new Scope(
            uuid(root, "clusterUid"),
            uuid(root, "namespaceUid"),
            matching(root, "generation", GENERATION));
    var deployments = deployments(root.get("deployments"));
    families(root.get("families"), deployments.keySet());

    var process = root.get("worldProcess");
    fields(process, Set.of("containerId", "deploymentUid", "imageDigest", "podUid"));
    matching(process, "containerId", CONTAINER_ID);
    requireDeployed(process, deployments.get(WORLD), null);
    installation =
        new Installation(
            scope,
            uuid(process, "deploymentUid"),
            deployments.get(WORLD).image(),
            uuid(process, "podUid"));

    var cohort = root.get("issuerCohort");
    if (cohort == null) throw invalid("issuerCohort");
    cohortBytes = WorldFirstWalkIssuerCohort.canonicalBytes(cohort);
    var cohortScope = cohort.get("scope");
    if (!scope.clusterUid().equals(uuid(cohortScope, "clusterUid"))
        || !scope.namespaceUid().equals(uuid(cohortScope, "namespaceUid"))
        || !scope.generation().equals(text(cohortScope, "generation"))) {
      throw invalid("cohort scope");
    }
    requireDeployed(cohort.get("gameSession"), deployments.get("game-session-service"), null);
    for (String member : Set.of("redis-cache", "redis-coord", "redis-coord-replica")) {
      var row = cohort.get("redis").get(member);
      requireDeployed(row, deployments.get(member), row.get("deploymentGeneration"));
    }
  }

  /** Strict bounded decode. Only exact RFC 8785 bytes of the closed schema are accepted. */
  public static WorldFirstWalkInstallationArtifact parse(byte[] canonicalBytes) {
    if (canonicalBytes == null || canonicalBytes.length == 0 || canonicalBytes.length > MAX_BYTES) {
      throw invalid("artifact size");
    }
    return RecentlyDecoded.bytes(RECENT, canonicalBytes, () -> decode(canonicalBytes));
  }

  private static WorldFirstWalkInstallationArtifact decode(byte[] canonicalBytes) {
    byte[] bytes = canonicalBytes.clone();
    final JsonNode root;
    try {
      String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      root = JSON.readTree(text);
      if (!Arrays.equals(bytes, Rfc8785CanonicalJson.canonicalizeUtf8(text))) {
        throw invalid("canonical artifact bytes");
      }
    } catch (JacksonException | IOException malformed) {
      throw invalid("artifact bytes");
    }
    return new WorldFirstWalkInstallationArtifact(bytes, root);
  }

  public byte[] exactBytes() {
    return exactBytes.clone();
  }

  public String digest() {
    return digest;
  }

  public UUID artifactId() {
    return artifactId;
  }

  public UUID installationId() {
    return installationId;
  }

  /** The World Pod and install scope this artifact was observed for. */
  public Installation installation() {
    return installation;
  }

  public byte[] cohortBytes() {
    return cohortBytes.clone();
  }

  Identity identity(long revision) {
    var scope = installation.scope();
    return new Identity(
        revision, digest, scope.clusterUid(), scope.namespaceUid(), scope.generation());
  }

  /** One observed installation generation in one namespace. */
  public record Scope(UUID clusterUid, UUID namespaceUid, String generation) {
    public Scope {
      requireNonNil(clusterUid);
      requireNonNil(namespaceUid);
      if (generation == null || !GENERATION.matcher(generation).matches()) {
        throw invalid("generation");
      }
    }
  }

  /**
   * The exact World Pod that may use a registration. The artifact also records the container the
   * install tool saw, but that is evidence only: a container restarted in place keeps the Pod, its
   * image and its settings, and no process can read its own container ID from Kubernetes.
   */
  public record Installation(
      Scope scope, UUID worldDeploymentUid, String worldImage, UUID worldPodUid) {
    public Installation {
      Objects.requireNonNull(scope, "scope");
      requireNonNil(worldDeploymentUid);
      requireNonNil(worldPodUid);
      if (worldImage == null || !IMAGE.matcher(worldImage).matches()) throw invalid("World image");
    }
  }

  private record Deployment(UUID uid, long generation, String image, String imageDigest) {}

  private static Map<String, Deployment> deployments(JsonNode rows) {
    if (rows == null || !rows.isArray()) throw invalid("deployments");
    var result = new HashMap<String, Deployment>();
    var uids = new HashSet<UUID>();
    String previous = "";
    for (JsonNode row : rows) {
      fields(
          row, Set.of("name", "container", "uid", "deploymentGeneration", "specDigest", "image"));
      String name = text(row, "name");
      if (previous.compareTo(name) >= 0) throw invalid("sorted unique deployments");
      previous = name;
      if (!REQUIRED_DEPLOYMENTS.contains(name) && !WHOLE_WRITERS.containsValue(name)) {
        throw invalid("unlisted deployment");
      }
      equal(row, "container", name);
      matching(row, "specDigest", DIGEST);
      var image = IMAGE.matcher(text(row, "image"));
      var generation = row.get("deploymentGeneration");
      if (!image.matches()
          || !generation.isIntegralNumber()
          || !generation.canConvertToLong()
          || generation.longValue() <= 0) throw invalid("deployment image or generation");
      UUID uid = uuid(row, "uid");
      if (!uids.add(uid)) throw invalid("distinct deployments");
      result.put(name, new Deployment(uid, generation.longValue(), image.group(), image.group(1)));
    }
    if (!result.keySet().containsAll(REQUIRED_DEPLOYMENTS)) throw invalid("required deployments");
    return result;
  }

  private static void families(JsonNode rows, Set<String> deployed) {
    if (rows == null || !rows.isArray()) throw invalid("families");
    var found = new HashSet<String>();
    String previous = "";
    for (JsonNode row : rows) {
      if (!row.isObject()) throw invalid("family");
      String family = text(row, "familyId");
      if (previous.compareTo(family) >= 0) throw invalid("sorted unique families");
      previous = family;
      found.add(family);
      if (REQUIRED_FAMILIES.contains(family)) {
        fields(row, Set.of("familyId", "state", "ownerEvidenceDigest"));
        equal(row, "state", "REQUIRED");
        matching(row, "ownerEvidenceDigest", DIGEST);
      } else if (EXCLUDED_EMPTY.contains(family) || EXCLUDED_GAPS.containsKey(family)) {
        excluded(row, family, deployed);
      } else {
        throw invalid("unlisted family");
      }
    }
    if (found.size() != REQUIRED_FAMILIES.size() + EXCLUDED_GAPS.size() + EXCLUDED_EMPTY.size()) {
      throw invalid("complete family roster");
    }
  }

  private static void excluded(JsonNode row, String family, Set<String> deployed) {
    boolean empty = "EMPTY".equals(text(row, "storeState"));
    if (empty) {
      fields(
          row,
          Set.of(
              "familyId",
              "state",
              "storeState",
              "storeEvidenceDigest",
              "writerState",
              "writerEvidenceDigest"));
      matching(row, "storeEvidenceDigest", DIGEST);
    } else {
      // An unread store keeps its gap name; it is never recorded as empty.
      fields(
          row,
          Set.of(
              "familyId", "state", "storeState", "gapId", "writerState", "writerEvidenceDigest"));
      equal(row, "storeState", "UNPROVEN_GAP");
      if (!text(row, "gapId").equals(EXCLUDED_GAPS.get(family))) throw invalid("family gap");
    }
    equal(row, "state", "NOT_PARTICIPATING");
    matching(row, "writerEvidenceDigest", DIGEST);
    String writer = WHOLE_WRITERS.get(family);
    equal(row, "writerState", writer != null && !deployed.contains(writer) ? "ABSENT" : "OFF");
  }

  private static void requireDeployed(JsonNode member, Deployment deployment, JsonNode generation) {
    if (!deployment.uid().equals(uuid(member, "deploymentUid"))
        || !deployment.imageDigest().equals(text(member, "imageDigest"))
        || (generation != null && generation.longValue() != deployment.generation())) {
      throw invalid("process differs from its deployment");
    }
    uuid(member, "podUid");
  }

  private static void fields(JsonNode node, Set<String> expected) {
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

  private static String matching(JsonNode node, String field, Pattern pattern) {
    String value = text(node, field);
    if (!pattern.matcher(value).matches()) throw invalid(field);
    return value;
  }

  private static UUID uuid(JsonNode node, String field) {
    String value = text(node, field);
    try {
      UUID result = UUID.fromString(value);
      if (result.toString().equals(value)) return requireNonNil(result);
    } catch (IllegalArgumentException malformed) {
      // Refused below with the field name only.
    }
    throw invalid(field);
  }

  private static UUID requireNonNil(UUID value) {
    if (value == null || value.equals(new UUID(0, 0))) throw invalid("identity");
    return value;
  }

  private static IllegalArgumentException invalid(String what) {
    return new IllegalArgumentException("Exact first-walk installation required: " + what);
  }
}
