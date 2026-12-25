package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class WorldFirstWalkInstallationArtifactTest {
  @Test
  void acceptsOnlyTheExactCanonicalBytes() {
    byte[] bytes = WorldFirstWalkInstallationFixture.bytes(root -> {});
    var artifact = WorldFirstWalkInstallationArtifact.parse(bytes);
    assertThat(artifact.exactBytes()).isEqualTo(bytes);
    assertThat(artifact.installation()).isEqualTo(WorldFirstWalkInstallationFixture.INSTALLATION);
    assertThat(artifact.identity(3).digest()).isEqualTo(artifact.digest());
    String text = new String(bytes, StandardCharsets.UTF_8);
    for (String changed :
        new String[] {
          text + "\n",
          text + "{}",
          text.replaceFirst("\\{", "{ "),
          text.replaceFirst("\\{", "{\"artifactId\":\"" + UUID.randomUUID() + "\",")
        }) {
      assertThatThrownBy(() ->
              WorldFirstWalkInstallationArtifact.parse(changed.getBytes(StandardCharsets.UTF_8)))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() ->
            WorldFirstWalkInstallationArtifact.parse(
                new byte[WorldFirstWalkInstallationArtifact.MAX_BYTES + 1]))
        .hasMessageContaining("artifact size");
  }

  static Stream<Arguments> refused() {
    return Stream.of(
        refusal("other namespace", root -> root.put("namespace", "test")),
        refusal("other environment", root -> root.put("environment", "production")),
        refusal("full inventory members", root -> root.putArray("members")),
        refusal(
            "other schema",
            root -> root.put("schema", "firemud-runtime-installation-inventory/v1")),
        refusal(
            "other cohort scope",
            root -> root.withObject("/issuerCohort/scope").put("generation", "other")),
        refusal(
            "other issuer layout",
            root -> root.withObject("/issuerCohort/layout").put("partitionCount", 2)),
        refusal(
            "World process outside its deployment",
            root ->
                root.withObject("/worldProcess")
                    .put("deploymentUid", UUID.randomUUID().toString())),
        refusal(
            "Redis cohort outside its deployment",
            root ->
                root.withObject("/issuerCohort/redis/redis-coord").put("deploymentGeneration", 9)),
        refusal("missing deployment", root -> ((ArrayNode) root.get("deployments")).remove(0)),
        refusal(
            "early Gateway",
            root -> {
              var rows = (ArrayNode) root.get("deployments");
              var gateway = (ObjectNode) rows.get(rows.size() - 1).deepCopy();
              gateway
                  .put("name", "x-spring-cloud-gateway")
                  .put("container", "x-spring-cloud-gateway");
              gateway.put("uid", UUID.randomUUID().toString());
              rows.add(gateway);
            }),
        refusal("missing family", root -> ((ArrayNode) root.get("families")).remove(0)),
        refusal(
            "unlisted family",
            root -> family(root, "social-guild").put("familyId", "social-other")),
        refusal(
            "required family not participating",
            root -> family(root, "postgres-owner-storage").put("state", "NOT_PARTICIPATING")),
        refusal(
            "excluded family with a running writer",
            root -> family(root, "plugin-store").put("writerState", "ON")),
        refusal(
            "absent writer that is deployed",
            root -> family(root, "asset-manifest-store").put("writerState", "ABSENT")),
        refusal(
            "wrong gap name",
            root -> family(root, "plugin-store").put("gapId", "SOCIAL_GUILD_STORE_UNPROVEN")),
        refusal(
            "legacy queue without empty proof",
            root -> {
              var row = family(root, "legacy-numeric-move-pickup-queue");
              row.remove("storeEvidenceDigest");
              row.put("storeState", "UNPROVEN_GAP").put("gapId", "PLUGIN_STORE_UNPROVEN");
            }));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refused")
  void refusesEveryRosterOrScopeMismatch(String name, Consumer<ObjectNode> change) {
    assertThatThrownBy(() ->
            WorldFirstWalkInstallationArtifact.parse(
                WorldFirstWalkInstallationFixture.bytes(change)))
        .as(name)
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static Arguments refusal(String name, Consumer<ObjectNode> change) {
    return Arguments.of(name, change);
  }

  private static ObjectNode family(ObjectNode root, String id) {
    for (var row : root.get("families")) {
      if (row.get("familyId").textValue().equals(id)) return (ObjectNode) row;
    }
    throw new AssertionError(id);
  }
}
