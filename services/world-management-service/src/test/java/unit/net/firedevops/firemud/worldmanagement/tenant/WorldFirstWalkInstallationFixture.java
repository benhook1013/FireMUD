package net.firedevops.firemud.worldmanagement.tenant;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.worldmanagement.tenant.WorldFirstWalkInstallationArtifact.Installation;
import net.firedevops.firemud.worldmanagement.tenant.WorldFirstWalkInstallationArtifact.Scope;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Controlled synthetic first-walk observation; it proves no real installation. */
final class WorldFirstWalkInstallationFixture {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  static final Installation INSTALLATION =
      new Installation(
          new Scope(
              UUID.fromString("00000000-0000-0000-0000-00000000000c"),
              UUID.fromString("00000000-0000-0000-0000-00000000000d"),
              "controlled-generation"),
          UUID.fromString("00000000-0000-0000-0000-000000000071"),
          "registry/world-management-service@sha256:" + "a".repeat(64),
          UUID.fromString("00000000-0000-0000-0000-0000000001f4"));

  private WorldFirstWalkInstallationFixture() {}

  static byte[] bytes(Consumer<ObjectNode> change) {
    try (var input =
        WorldFirstWalkInstallationFixture.class.getResourceAsStream(
            "/controlled-first-walk-installation.json")) {
      var root = (ObjectNode) JSON.readTree(input);
      change.accept(root);
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(root));
    } catch (IOException unreadable) {
      throw new UncheckedIOException(unreadable);
    }
  }
}
