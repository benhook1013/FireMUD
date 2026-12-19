package net.firedevops.firemud.gamesession.data;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.gamesession.data.RunOwnedRuntimeCatalogCapture.Capture;
import net.firedevops.firemud.gamesession.data.RunOwnedRuntimeCatalogCapture.SourceSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class RunOwnedRuntimeCatalogOutputTest {
  private static final UUID REQUEST_ID = UUID.fromString("6b539665-4065-4afb-813c-869250486adb");
  private static final byte[] WORLD_CATALOG =
      """
      {"schema":"world-runtime-family-catalog/v1","owner":"world-management-service","catalogEpoch":"11",
       "families":[{"familyId":"world_instance","relation":"world_instance","component":"",
        "role":"LIFECYCLE","stateClass":"S3","freshDisposition":"REQUIRED_LIFECYCLE"}],
       "schemaFacts":[{"kind":"TABLE","identity":"world_instance",
        "definitionDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}
      """
          .getBytes(UTF_8);

  @TempDir Path fixtureDirectory;

  private Path directory;

  @BeforeEach
  void setPrivatePermissions() throws IOException {
    directory = fixtureDirectory.toRealPath();
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
  }

  @Test
  void publishesClosedJsonWithTheOriginalExactOwnerFrameAndPrivateMode() throws IOException {
    var captured = fixture();
    RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, captured);

    Path path = directory.resolve("catalogs.json");
    var json = JsonMapper.builder().build().readTree(Files.readAllBytes(path));
    assertThat(json.propertyNames())
        .containsExactly("schema", "targetNamespace", "readRequestId", "sources");
    assertThat(json.get("schema").asString())
        .isEqualTo("firemud-run-owned-runtime-catalog-capture/v1");
    assertThat(json.get("targetNamespace").asString()).isEqualTo("dev");
    assertThat(json.get("readRequestId").asString()).isEqualTo(REQUEST_ID.toString());
    var sources = json.get("sources");
    assertThat(sources.propertyNames())
        .containsExactly(
            "world-management-service",
            "entity-management-service",
            "automation-scripting-service",
            "social-groups-service",
            "game-session-service");
    Map.of(
            "world-management-service", captured.world(),
            "entity-management-service", captured.entity(),
            "automation-scripting-service", captured.automation(),
            "social-groups-service", captured.social(),
            "game-session-service", captured.gameSession())
        .forEach((owner, expected) -> {
          var source = sources.get(owner);
          assertThat(source.propertyNames())
              .containsExactly("catalogEpoch", "catalogDigest", "exactFrame");
          assertThat(source.get("catalogEpoch").isIntegralNumber()).isTrue();
          assertThat(source.get("catalogEpoch").asLong()).isEqualTo(expected.catalogEpoch());
          assertThat(source.get("catalogDigest").asString()).isEqualTo(expected.catalogDigest());
          assertThat(source.get("exactFrame").asString())
              .isEqualTo(Base64.getEncoder().encodeToString(expected.exactFrame().toByteArray()));
        });
    byte[] frame =
        Base64.getDecoder()
            .decode(sources.get("world-management-service").get("exactFrame").asString());
    assertThat(WorldRuntimeFamilyCatalogCodec.evidenceFromStored(frame))
        .isEqualTo(captured.world().evidence());
    assertThat(Files.getPosixFilePermissions(path))
        .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    assertEntries("catalogs.json");
  }

  @Test
  void exactRetryReadsBackTheOriginalAndConflictPreservesItsBytes() throws IOException {
    var captured = fixture();
    RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, captured);
    Path path = directory.resolve("catalogs.json");
    byte[] original = Files.readAllBytes(path);
    Object key = Files.readAttributes(path, BasicFileAttributes.class).fileKey();

    RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, fixture());
    assertThat(Files.readAttributes(path, BasicFileAttributes.class).fileKey()).isEqualTo(key);
    assertThat(Files.readAllBytes(path)).isEqualTo(original);
    assertThatThrownBy(
            () -> RunOwnedRuntimeCatalogOutput.publish(directory, new UUID(0, 9), captured))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Conflicting retained catalog capture");
    var changedFrame =
        new SourceSnapshot<>(
            captured.gameSession().evidence(),
            ByteString.copyFrom(new byte[] {56}),
            captured.gameSession().catalogEpoch(),
            captured.gameSession().catalogDigest());
    var changed =
        new Capture(
            captured.world(),
            captured.entity(),
            captured.automation(),
            captured.social(),
            changedFrame);
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, changed))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Conflicting retained catalog capture");
    assertThat(Files.readAllBytes(path)).isEqualTo(original);
    assertEntries("catalogs.json");
  }

  @Test
  void missingSourceLeavesNoPartialOutput() throws IOException {
    var complete = fixture();
    var partial =
        new Capture(
            complete.world(), complete.entity(), complete.automation(), complete.social(), null);
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, partial))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Incomplete runtime catalog source for game-session-service");
    assertEntries();
  }

  @Test
  void refusesSymlinkAndLeavesItsDestinationUntouched() throws IOException {
    Path other = Files.writeString(directory.resolve("other"), "original");
    Path path = Files.createSymbolicLink(directory.resolve("catalogs.json"), other);
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, fixture()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Invalid retained catalog capture target");
    assertThat(Files.isSymbolicLink(path)).isTrue();
    assertThat(Files.readString(other)).isEqualTo("original");
    assertEntries("catalogs.json", "other");
  }

  @Test
  void refusesExistingIdenticalBytesWithAnUnsafeMode() throws IOException {
    var captured = fixture();
    RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, captured);
    Path path = directory.resolve("catalogs.json");
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, captured))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Invalid retained catalog capture target");
    assertEntries("catalogs.json");
  }

  @Test
  void refusesInheritedSetgidAndAliasedRetainedOutput() throws IOException {
    Files.setAttribute(directory, "unix:mode", 02700);
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, fixture()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Expected a private fixture directory");
    Files.setAttribute(directory, "unix:mode", 0700);
    RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, fixture());
    Files.createLink(directory.resolve("alias"), directory.resolve("catalogs.json"));
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, fixture()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Invalid retained catalog capture target");
    assertEntries("catalogs.json", "alias");
  }

  @Test
  void refusesNonprivateAndAliasedDirectories() throws IOException {
    Path alias = Files.createSymbolicLink(directory.resolve("alias"), directory);
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(alias, REQUEST_ID, fixture()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Expected a private fixture directory");
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
    assertThatThrownBy(() -> RunOwnedRuntimeCatalogOutput.publish(directory, REQUEST_ID, fixture()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Expected a private fixture directory");
    assertEntries("alias");
  }

  private void assertEntries(String... expected) throws IOException {
    try (var entries = Files.list(directory)) {
      assertThat(
              entries.map(path -> Objects.requireNonNull(path.getFileName()).toString()).toList())
          .containsExactlyInAnyOrder(expected);
    }
  }

  private static Capture fixture() {
    var world =
        new WorldRuntimeFamilyCatalog.Evidence(
            new WorldRuntimeFamilyCatalog.Request(REQUEST_ID, "dev"),
            new UUID(0, 1),
            WorldRuntimeFamilyCatalog.fromStored(WORLD_CATALOG));
    return new Capture(
        new SourceSnapshot<>(
            world,
            ByteString.copyFrom(WorldRuntimeFamilyCatalogCodec.evidenceBytes(world)),
            world.catalog().catalogEpoch(),
            world.catalog().digest()),
        sampleSource(22),
        sampleSource(33),
        sampleSource(44),
        sampleSource(55));
  }

  private static <E> SourceSnapshot<E> sampleSource(int epoch) {
    return new SourceSnapshot<>(
        null,
        ByteString.copyFrom(new byte[] {(byte) epoch}),
        epoch,
        "sha256:" + Integer.toHexString(epoch).repeat(32));
  }
}
