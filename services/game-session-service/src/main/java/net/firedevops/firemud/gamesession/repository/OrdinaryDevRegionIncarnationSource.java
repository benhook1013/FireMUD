package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence;
import org.jooq.DSLContext;
import tools.jackson.databind.JsonNode;

/**
 * Region storage incarnation for {@code playable-dev}, taken from the coordination Redis pair that
 * World's current first-walk registration retained. A revoked registration refuses every read.
 *
 * <p>Only the Redis pair's storage and setup and the installation scope feed the value. A new
 * volume, append-only directory, image or configuration changes it. The run, container and pod IDs
 * are left out on purpose: a Redis that restarts with its volume and append-only file intact is the
 * same store, so its regions must stay playable (see "Failover vs Cold Start vs Reset" in
 * design/architecture/system-architecture-redis-reset-and-recovery.md). So are the Deployment's
 * generation, which also counts every stop and start, and what the services' own logins may do,
 * which a new version may extend without touching the data. The value proves nothing about the
 * data: the timeline scripts refuse a store that lost or rolled back a region's ticks, and the
 * fence in PostgreSQL refuses an earlier owner. The registration keeps the process IDs, which are
 * compared with the running Redis when Account's admission checks are answered.
 */
final class OrdinaryDevRegionIncarnationSource implements CanonicalGameplayRegionIncarnationSource {
  static final String PROFILE = "firemud-first-walk-region/v1";
  private static final int READ_SECONDS = 5;
  private static final String PROCESS = "checked-live-against-world-registration";
  private static final String SETTINGS = "not-part-of-the-store";
  private static final String SCRIPTS = "first-walk-issuer-scripts/v1";
  private static final List<String> MEMBERS = List.of("redis-coord", "redis-coord-replica");
  private final Function<Deadline, FirstWalkIssuerCohortSourceCodec.Result> world;
  private final DSLContext dsl;
  private final Set<RegionScope> withoutEarlierWork = ConcurrentHashMap.newKeySet();

  OrdinaryDevRegionIncarnationSource(GrpcFirstWalkIssuerCohortSourceClient world, DSLContext dsl) {
    this(deadline -> world.readCurrent(UUID.randomUUID(), deadline), dsl);
    Objects.requireNonNull(world, "world");
  }

  OrdinaryDevRegionIncarnationSource(
      Function<Deadline, FirstWalkIssuerCohortSourceCodec.Result> world, DSLContext dsl) {
    this.world = Objects.requireNonNull(world, "world");
    this.dsl = Objects.requireNonNull(dsl, "dsl");
  }

  @Override
  public StableEvidence readCurrent(RegionScope scope) {
    Objects.requireNonNull(scope, "scope");
    try {
      requireNoWorkBeforeItsFirstRun(scope);
      return evidence(scope, world.apply(Deadline.after(READ_SECONDS, TimeUnit.SECONDS)));
    } catch (IOException | RuntimeException unavailable) {
      throw new IllegalStateException(
          "Current first-walk region incarnation is unavailable", unavailable);
    }
  }

  /**
   * A region that never ran must not have a MOVE. One that did run may still have the MOVE of an
   * earlier process open: its next owner has that ended by World before it runs another.
   */
  private void requireNoWorkBeforeItsFirstRun(RegionScope scope) {
    if (withoutEarlierWork.contains(scope)) return;
    if (dsl.resultQuery(
                """
                SELECT 1 FROM game_session_movement_root root
                WHERE root.tenant_id = ? AND root.game_instance_id = ? AND root.region_id = ?
                  AND NOT EXISTS (
                    SELECT 1 FROM game_session_region_runtime_status status
                    WHERE status.tenant_id = root.tenant_id
                      AND status.game_instance_id = root.game_instance_id
                      AND status.region_id = root.region_id)
                LIMIT 1
                """,
                scope.tenantId(),
                scope.gameInstanceId(),
                scope.regionId())
            .queryTimeout(READ_SECONDS)
            .fetchOne()
        != null) {
      throw new IllegalStateException("Region has a MOVE from before its first run");
    }
    withoutEarlierWork.add(scope);
  }

  static StableEvidence evidence(
      RegionScope scope, FirstWalkIssuerCohortSourceCodec.Result registered) throws IOException {
    var cohort = registered.cohort();
    var identity = registered.request().identity();
    var primary = cohort.get("redis").get(MEMBERS.get(0));
    var installation = new LinkedHashMap<String, Object>();
    installation.put("profile", PROFILE);
    installation.put("clusterUid", identity.clusterUid().toString());
    installation.put("namespaceUid", identity.namespaceUid().toString());
    installation.put("generation", identity.generation());
    installation.put(
        "redis",
        members(
            cohort,
            "deploymentUid",
            "imageDigest",
            "nodeUid",
            "pvUid",
            "pvcUid",
            "storageDirectoryIdentity",
            "aofDirectoryIdentity",
            "configDigest"));
    String attestation = digest(installation);
    var scripts = new LinkedHashMap<String, Object>();
    scripts.put("installedScript", cohort.get("installedScript"));
    scripts.put("installedInitialScript", cohort.get("installedInitialScript"));
    var nodes = new ArrayList<String>();
    for (String member : MEMBERS) {
      nodes.add(member + "/" + text(cohort.get("redis").get(member), "pvcUid"));
    }
    nodes.sort(null);
    var target =
        new ExpectedTargetDeploymentEvidence(
            text(primary, "deploymentUid"),
            SETTINGS,
            nodes,
            text(primary, "imageDigest"),
            SCRIPTS,
            "sha256:" + digest(scripts),
            "READY",
            PROCESS,
            PROCESS,
            digest(members(cohort, "pvUid", "pvcUid", "storageDirectoryIdentity")),
            digest(members(cohort, "pvUid", "aofDirectoryIdentity")));
    return StableEvidence.fromCurrentSource(
        scope,
        "firemud-world-first-walk:" + identity.namespaceUid(),
        attestation,
        target,
        plain(text(primary, "coordOpsRoAclDigest")),
        plain(text(primary, "configDigest")),
        true,
        PROFILE,
        attestation,
        // World registers only a roster whose recovery controller does not take part.
        true,
        digest(Map.of("installation", attestation, "recoveryController", "NOT_PARTICIPATING")),
        // requireNoWorkBeforeItsFirstRun refused any MOVE of a region that never ran.
        true,
        digest(
            Map.of(
                "installation",
                attestation,
                "region",
                scope.tenantRegionTag(),
                "movesBeforeFirstRun",
                0)));
  }

  private static List<Map<String, String>> members(JsonNode cohort, String... fields) {
    var result = new ArrayList<Map<String, String>>();
    for (String member : MEMBERS) {
      var row = new LinkedHashMap<String, String>();
      for (String field : fields) row.put(field, text(cohort.get("redis").get(member), field));
      result.add(row);
    }
    return result;
  }

  private static String text(JsonNode row, String field) {
    var value = row.get(field);
    if (value == null || !value.isTextual() || value.textValue().isBlank()) {
      throw new IllegalStateException("First-walk coordination evidence is incomplete");
    }
    return value.textValue();
  }

  private static String digest(Object value) throws IOException {
    return CanonicalGameplayRegionIncarnationSource.digestBytes(
        Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value)));
  }

  private static String plain(String prefixedDigest) {
    return prefixedDigest.substring("sha256:".length());
  }
}
