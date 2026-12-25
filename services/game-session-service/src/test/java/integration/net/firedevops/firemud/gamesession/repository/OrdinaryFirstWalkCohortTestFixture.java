package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.common.world.WorldFirstWalkIssuerCohort;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountInitialBarrierRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution;
import tools.jackson.databind.node.ObjectNode;

/**
 * World's controlled answer about its one current registration. The cohort starts from the shared
 * controlled cohort and takes its live fields from the real Redis server and packaged scripts.
 */
final class OrdinaryFirstWalkCohortTestFixture
    implements OrdinaryFirstWalkIssuerCurrentness.CohortSource {
  private static final Path CONTROLLED =
      Path.of(
          "../common-platform-core/src/test/resources/controlled-first-walk-issuer-cohort.json");
  final Path podUid;
  private volatile Identity current;
  private volatile byte[] cohort;

  OrdinaryFirstWalkCohortTestFixture(Path directory) throws IOException {
    podUid =
        Files.writeString(directory.resolve("pod-uid"), "00000000-0000-0000-0000-0000000000c8");
  }

  /** Registers a newer revision observed from this Redis INFO server section. */
  Identity register(String redisServerInfo) {
    try {
      var node =
          (ObjectNode) WorldFirstWalkIssuerCohort.parse(Files.readAllBytes(CONTROLLED)).deepCopy();
      var primary = (ObjectNode) node.get("redis").get("redis-coord");
      primary.put("runId", info(redisServerInfo, "run_id"));
      primary.put("redisBuildId", info(redisServerInfo, "redis_build_id"));
      primary.put("redisVersion", info(redisServerInfo, "redis_version"));
      script(
          node,
          "installedScript",
          CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution.DESCRIPTOR_PATH,
          CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution.RESOURCE_PATH);
      script(
          node,
          "installedInitialScript",
          CanonicalGameplayAccountInitialBarrierRedisScriptContribution.DESCRIPTOR_PATH,
          CanonicalGameplayAccountInitialBarrierRedisScriptContribution.RESOURCE_PATH);
      var scope = node.get("scope");
      long revision = current == null ? 1 : current.revision() + 1;
      cohort = WorldFirstWalkIssuerCohort.canonicalBytes(node);
      current =
          new Identity(
              revision,
              FirstWalkIssuerCohortSourceCodec.digest(("registration-" + revision).getBytes()),
              UUID.fromString(scope.get("clusterUid").textValue()),
              UUID.fromString(scope.get("namespaceUid").textValue()),
              scope.get("generation").textValue());
      return current;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  @Override
  public FirstWalkIssuerCohortSourceCodec.Result read(
      FirstWalkIssuerCohortSourceCodec.Request request, Deadline deadline) {
    if (!request.identity().equals(current)) {
      throw new IllegalStateException("Expected first-walk registration is not current");
    }
    return new FirstWalkIssuerCohortSourceCodec.Result(
        request, cohort, FirstWalkIssuerCohortSourceCodec.digest(cohort));
  }

  static String info(String section, String field) {
    return section
        .lines()
        .filter(line -> line.startsWith(field + ":"))
        .map(line -> line.substring(field.length() + 1).strip())
        .findFirst()
        .orElseThrow();
  }

  private static void script(ObjectNode cohort, String field, String descriptor, String script)
      throws IOException {
    var value = (ObjectNode) cohort.get(field);
    value.put("descriptorSha256", resourceDigest(descriptor));
    value.put("scriptSha256", resourceDigest("/" + script));
  }

  private static String resourceDigest(String resource) throws IOException {
    try (var stream = OrdinaryFirstWalkCohortTestFixture.class.getResourceAsStream(resource)) {
      return FirstWalkIssuerCohortSourceCodec.digest(stream.readAllBytes())
          .substring("sha256:".length());
    }
  }
}
