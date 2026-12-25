package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.WorldFirstWalkIssuerCohort;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerLayoutBootstrapRepository.TrustedLayoutDescriptor;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerMemberV2Value.Incarnation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Maps World's current first-walk cohort to the fixed issuer layout and to the storage incarnation
 * that the issuer anchor and the INITIAL barrier retain.
 *
 * <p>An installed anchor compares its incarnation byte for byte for as long as it exists. The
 * incarnation therefore names only the durable storage, build and scripts. Values that an ordinary
 * restart changes (run ID, Pod, container, revision) are left out and are checked live against the
 * registration by {@link OrdinaryFirstWalkIssuerCurrentness} on every read instead.
 */
final class OrdinaryFirstWalkIssuerLayoutSource {
  private static final String INCARNATION_SCHEMA = "firemud-first-walk-storage-incarnation/v1";
  private static final String LIVE_CHECKED = "checked-live-against-world-registration";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final OrdinaryFirstWalkIssuerCurrentness currentness;

  OrdinaryFirstWalkIssuerLayoutSource(OrdinaryFirstWalkIssuerCurrentness currentness) {
    this.currentness = Objects.requireNonNull(currentness);
  }

  /** What one freshly checked registration says; nothing here is authority after its use. */
  record Prepared(
      Identity registration, UUID requestId, TrustedLayoutDescriptor layout, Storage storage) {}

  /** The restart-neutral evidence shared by the issuer and INITIAL Account incarnations. */
  record Storage(
      String digest,
      ExpectedTargetDeploymentEvidence deployment,
      String coordOpsRoAclDigest,
      String coordRedisConfigObservedDigest) {
    Incarnation incarnation(String attestorBinding) {
      return new Incarnation(
          attestorBinding, digest, deployment, coordOpsRoAclDigest, coordRedisConfigObservedDigest);
    }
  }

  Prepared prepare(
      Identity expected,
      Deadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var cohort = currentness.read(expected, deadline, budget).cohort();
    return new Prepared(expected, requestId(expected), layout(cohort), storage(cohort));
  }

  /** One issuer installation per namespace, so a newer registration retries the same request. */
  static UUID requestId(Identity registration) {
    return UUID.nameUUIDFromBytes(
        ("firemud:first-walk-issuer-bootstrap/v1:" + registration.namespaceUid())
            .getBytes(StandardCharsets.US_ASCII));
  }

  /** The registered layout must equal the one fixed in source and the canonical mapping. */
  static TrustedLayoutDescriptor layout(JsonNode cohort) {
    if (!CanonicalGameplayIssuerLayoutBootstrapIntent.MAPPING_IDENTITY.equals(
            WorldFirstWalkIssuerCohort.PARTITION_MAPPING)
        || !Arrays.equals(
            canonical(WorldFirstWalkIssuerCohort.fixedLayout()), canonical(cohort.get("layout")))) {
      throw new IllegalStateException("The first-walk issuer layout is fixed");
    }
    return new TrustedLayoutDescriptor(
        WorldFirstWalkIssuerCohort.ISSUER,
        BigInteger.valueOf(WorldFirstWalkIssuerCohort.LAYOUT_VERSION),
        BigInteger.valueOf(WorldFirstWalkIssuerCohort.PARTITION_COUNT),
        BigInteger.valueOf(WorldFirstWalkIssuerCohort.PARTITION_CAPACITY),
        WorldFirstWalkIssuerCohort.PARTITION_MAPPING,
        canonical(cohort.get("layout")));
  }

  static Storage storage(JsonNode cohort) {
    var redis = cohort.get("redis");
    var primary = redis.get("redis-coord");
    var replica = redis.get("redis-coord-replica");
    String namespaceUid = text(cohort.get("scope"), "namespaceUid");
    var root = JsonNodeFactory.instance.objectNode();
    root.put("schema", INCARNATION_SCHEMA);
    root.put("namespaceUid", namespaceUid);
    root.set("layout", cohort.get("layout").deepCopy());
    root.set("installedScript", cohort.get("installedScript").deepCopy());
    root.set("installedInitialScript", cohort.get("installedInitialScript").deepCopy());
    for (var member : List.of(primary, replica)) {
      var stable = root.putObject(text(member, "role"));
      for (String field : List.of("nodeUid", "pvUid", "pvcUid", "redisBuildId", "redisVersion")) {
        stable.put(field, text(member, field));
      }
    }
    var scripts = JsonNodeFactory.instance.objectNode();
    scripts.set("installedScript", cohort.get("installedScript").deepCopy());
    scripts.set("installedInitialScript", cohort.get("installedInitialScript").deepCopy());
    var deployment =
        new ExpectedTargetDeploymentEvidence(
            namespaceUid + "/redis-coord",
            LIVE_CHECKED,
            List.of(
                "redis-coord-replica/" + text(replica, "pvcUid"),
                "redis-coord/" + text(primary, "pvcUid")),
            text(primary, "redisVersion") + "/" + text(primary, "redisBuildId"),
            "first-walk-installed-scripts/v1",
            CanonicalGameplayIssuerMemberV2Codec.sha256(canonical(scripts)),
            "READY",
            LIVE_CHECKED,
            LIVE_CHECKED,
            "pv/" + text(primary, "pvUid"),
            "observed-at-registration/pvc/" + text(primary, "pvcUid"));
    return new Storage(
        CanonicalGameplayIssuerMemberV2Codec.sha256(canonical(root)),
        deployment,
        text(primary, "coordOpsRoAclDigest"),
        text(primary, "configDigest"));
  }

  private static String text(JsonNode node, String field) {
    return node.get(field).textValue();
  }

  private static byte[] canonical(JsonNode value) {
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (IOException impossible) {
      throw new IllegalStateException("First-walk storage evidence is not canonical", impossible);
    }
  }
}
