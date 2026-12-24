package net.firedevops.firemud.common.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class FirstWalkIssuerCohortSourceCodecTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Identity IDENTITY =
      new Identity(
          7,
          "sha256:" + "a".repeat(64),
          UUID.fromString("00000000-0000-0000-0000-00000000000c"),
          UUID.fromString("00000000-0000-0000-0000-00000000000d"),
          "controlled-generation");

  @Test
  void exactAndCurrentReadsReturnTheRetainedCohortUnderTheCurrentRegistration() throws Exception {
    byte[] cohort = cohort();
    var request = new FirstWalkIssuerCohortSourceCodec.Request(UUID.randomUUID(), IDENTITY);
    var pinned = FirstWalkIssuerCohortSourceCodec.toRequest(request);
    var result =
        FirstWalkIssuerCohortSourceCodec.fromResponse(
            pinned, FirstWalkIssuerCohortSourceCodec.respond(pinned, IDENTITY, cohort));
    assertThat(result.request()).isEqualTo(request);
    assertThat(result.cohortBytes()).isEqualTo(cohort);
    assertThat(result.cohort().get("layout")).isEqualTo(JSON.readTree(cohort).get("layout"));

    var open = FirstWalkIssuerCohortSourceCodec.toCurrentRequest(UUID.randomUUID());
    var current =
        FirstWalkIssuerCohortSourceCodec.fromResponse(
            open, FirstWalkIssuerCohortSourceCodec.respond(open, IDENTITY, cohort));
    assertThat(current.request().identity()).isEqualTo(IDENTITY);
  }

  @Test
  void anotherRegistrationScopeOrCorrelationRefuses() throws Exception {
    byte[] cohort = cohort();
    var pinned =
        FirstWalkIssuerCohortSourceCodec.toRequest(
            new FirstWalkIssuerCohortSourceCodec.Request(UUID.randomUUID(), IDENTITY));
    var newer =
        new Identity(
            8,
            "sha256:" + "b".repeat(64),
            IDENTITY.clusterUid(),
            IDENTITY.namespaceUid(),
            IDENTITY.generation());
    assertThatThrownBy(() -> FirstWalkIssuerCohortSourceCodec.respond(pinned, newer, cohort))
        .isInstanceOf(IllegalStateException.class);
    var otherGeneration =
        new Identity(
            7,
            IDENTITY.digest(),
            IDENTITY.clusterUid(),
            IDENTITY.namespaceUid(),
            "other-generation");
    var open = FirstWalkIssuerCohortSourceCodec.toCurrentRequest(UUID.randomUUID());
    assertThatThrownBy(
            () -> FirstWalkIssuerCohortSourceCodec.respond(open, otherGeneration, cohort))
        .isInstanceOf(IllegalArgumentException.class);
    var answer = FirstWalkIssuerCohortSourceCodec.respond(open, IDENTITY, cohort);
    assertThatThrownBy(() -> FirstWalkIssuerCohortSourceCodec.fromResponse(pinned, answer))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void onlyTheClosedCohortWithTheFixedLayoutIsAccepted() throws Exception {
    refuses(root -> ((ObjectNode) root.get("layout")).put("partitionCount", 2));
    refuses(root -> ((ObjectNode) root.get("layout")).put("partitionCapacity", 256));
    refuses(root -> ((ObjectNode) root.get("layout")).put("partitionMapping", "other"));
    refuses(root -> ((ObjectNode) root.get("scope")).put("namespace", "dev"));
    refuses(root -> root.put("schema", "firemud-first-walk-issuer-cohort/v2"));
    refuses(root -> root.put("unlisted", true));
    refuses(root -> root.remove("installedInitialScript"));
    refuses(root ->
        ((ObjectNode) root.get("redis").get("redis-coord-replica"))
            .put("runId", root.get("redis").get("redis-coord").get("runId").textValue()));
    byte[] pretty =
        new String(cohort(), java.nio.charset.StandardCharsets.UTF_8)
            .replaceFirst("\\{", "{ ")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThatThrownBy(() -> WorldFirstWalkIssuerCohort.parse(pretty))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static void refuses(Consumer<ObjectNode> change) throws IOException {
    var root = (ObjectNode) JSON.readTree(cohort());
    change.accept(root);
    byte[] changed = Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(root));
    assertThatThrownBy(() -> WorldFirstWalkIssuerCohort.parse(changed))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static byte[] cohort() throws IOException {
    try (var stream =
        FirstWalkIssuerCohortSourceCodecTest.class.getResourceAsStream(
            "/controlled-first-walk-issuer-cohort.json")) {
      return stream.readAllBytes();
    }
  }
}
