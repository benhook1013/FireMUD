package net.firedevops.firemud.gamesession.data;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.gamesession.data.RunOwnedRuntimeCatalogCapture.Capture;
import net.firedevops.firemud.gamesession.data.RunOwnedRuntimeCatalogCapture.SourceSnapshot;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Publishes source observations inside the installer-owned disposable fixture mount. */
@SuppressFBWarnings(
    value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
    justification = "The protected fixture output requires this exact installer-owned mount.")
public final class RunOwnedRuntimeCatalogOutput {
  private static final Path DIRECTORY = Path.of("/run/firemud-kind-runtime-catalog");

  private static final String FILE_NAME = "catalogs.json";
  private static final String SCHEMA = "firemud-run-owned-runtime-catalog-capture/v1";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private RunOwnedRuntimeCatalogOutput() {}

  public static void publish(UUID requestId, Capture capture) throws IOException {
    publish(DIRECTORY, requestId, capture);
  }

  static void publish(Path directory, UUID requestId, Capture capture) throws IOException {
    byte[] bytes = encode(requestId, capture);
    var dir = attributes(directory);
    if (!dir.isDirectory()
        || mode(directory) != 0700
        || !directory.toAbsolutePath().normalize().equals(directory.toRealPath())) {
      throw new IOException("Expected a private fixture directory without symlinks");
    }

    Path target = directory.resolve(FILE_NAME);
    Path partial =
        Files.createTempFile(
            directory,
            "catalogs-",
            ".partial",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      UserPrincipal owner = attributes(partial).owner();
      if (!dir.owner().equals(owner)) {
        throw new IOException("Fixture directory must be owned by the capture process");
      }
      // Create-time permissions are masked by umask; restore only this private staging file.
      Files.getFileAttributeView(partial, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
          .setPermissions(PosixFilePermissions.fromString("rw-------"));
      requireOutputFile(partial, owner);
      try (var channel =
          FileChannel.open(partial, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
        var pending = ByteBuffer.wrap(bytes);
        while (pending.hasRemaining()) {
          channel.write(pending);
        }
        channel.force(true);
      }

      try {
        // A same-filesystem hard link atomically publishes the complete file and never replaces it.
        Files.createLink(target, partial);
      } catch (FileAlreadyExistsException occupied) {
        confirmExact(target, owner, bytes);
      }
    } finally {
      Files.delete(partial);
    }
  }

  private static void confirmExact(Path target, UserPrincipal owner, byte[] expected)
      throws IOException {
    var before = requireOutputFile(target, owner);
    if (before.size() != expected.length) {
      throw new IOException("Conflicting retained catalog capture");
    }
    byte[] actual;
    try (var input =
        Files.newInputStream(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      actual = input.readNBytes(expected.length + 1);
    }
    var after = requireOutputFile(target, owner);
    if (!Objects.equals(before.fileKey(), after.fileKey()) || !Arrays.equals(expected, actual)) {
      throw new IOException("Conflicting retained catalog capture");
    }
  }

  private static PosixFileAttributes requireOutputFile(Path path, UserPrincipal owner)
      throws IOException {
    var attributes = attributes(path);
    if (!attributes.isRegularFile()
        || !attributes.owner().equals(owner)
        || mode(path) != 0600
        || (int) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) != 1) {
      throw new IOException("Invalid retained catalog capture target");
    }
    return attributes;
  }

  private static PosixFileAttributes attributes(Path path) throws IOException {
    return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
  }

  private static int mode(Path path) throws IOException {
    return (int) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 07777;
  }

  private static byte[] encode(UUID requestId, Capture capture) {
    if (requestId == null || new UUID(0, 0).equals(requestId)) {
      throw new IllegalArgumentException("A durable non-nil catalog read request ID is required");
    }
    var document = JSON.createObjectNode();
    document.put("schema", SCHEMA);
    document.put("targetNamespace", "dev");
    document.put("readRequestId", requestId.toString());
    var sources = document.putObject("sources");
    add(sources, "world-management-service", capture.world());
    add(sources, "entity-management-service", capture.entity());
    add(sources, "automation-scripting-service", capture.automation());
    add(sources, "social-groups-service", capture.social());
    add(sources, "game-session-service", capture.gameSession());
    return JSON.writeValueAsBytes(document);
  }

  private static void add(ObjectNode sources, String owner, SourceSnapshot<?> snapshot) {
    if (snapshot == null
        || snapshot.catalogEpoch() <= 0
        || !snapshot.catalogDigest().matches("sha256:[0-9a-f]{64}")
        || snapshot.exactFrame().isEmpty()) {
      throw new IllegalArgumentException("Incomplete runtime catalog source for " + owner);
    }
    var source = sources.putObject(owner);
    source.put("catalogEpoch", snapshot.catalogEpoch());
    source.put("catalogDigest", snapshot.catalogDigest());
    source.put(
        "exactFrame", Base64.getEncoder().encodeToString(snapshot.exactFrame().toByteArray()));
  }
}
