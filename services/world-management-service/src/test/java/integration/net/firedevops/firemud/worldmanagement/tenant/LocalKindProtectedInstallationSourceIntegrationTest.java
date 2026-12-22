package net.firedevops.firemud.worldmanagement.tenant;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises transport framing and failures with a simulated owner. */
@EnabledOnOs(OS.LINUX)
class LocalKindProtectedInstallationSourceIntegrationTest {
  private static final byte[] ARTIFACT = "{ \"example\": \"ÃƒÂ©\" }\n".getBytes(UTF_8);
  private static final String PIN = WorldRuntimeFamilyCatalog.sha256(ARTIFACT);

  @TempDir(factory = ShortPrivateSocketDirectory.class)
  Path runDir;

  public static final class ShortPrivateSocketDirectory implements TempDirFactory {
    @Override
    public Path createTempDirectory(
        AnnotatedElementContext elementContext, ExtensionContext extensionContext)
        throws IOException {
      return Files.createTempDirectory(
          Path.of("/tmp").toRealPath(),
          "fm-w-",
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }
  }

  @Test
  void returnsPinnedExactBytesAndUsesANewConnectionForEachHold() throws Exception {
    runWithOwner(
        server -> {
          var exchangeIds = new ArrayList<String>();
          for (int i = 0; i < 2; i++) {
            try (var connection = server.accept()) {
              var input = input(connection);
              assertThat(input.readLine()).isEqualTo("ACQUIRE");
              sendArtifact(connection);
              for (String command : List.of("CURRENT", "CLOSE")) {
                String challenge = readScopedCommand(input, command);
                exchangeIds.add(challenge.substring(command.length() + 1));
                send(connection, "OK " + challenge + "\n");
              }
              assertThat(input.readLine()).isNull();
            }
          }
          assertThat(exchangeIds).hasSize(4).doesNotHaveDuplicates();
        },
        path -> {
          var source = new LocalKindProtectedInstallationSource(path, PIN);
          for (int i = 0; i < 2; i++) {
            try (var held = source.acquireCurrent()) {
              byte[] copy = held.exactArtifactBytes();
              assertThat(copy).isEqualTo(ARTIFACT);
              copy[0] = 0;
              assertThat(held.exactArtifactBytes()).isEqualTo(ARTIFACT);
              held.requireCurrent();
            }
          }
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"rw-------", "r--------"})
  void permitsDatabaseStartupBeforeOwnerPinAndRefusesReplacement(String permissions)
      throws Exception {
    runWithOwner(
        server -> {
          try (var connection = server.accept()) {
            var input = input(connection);
            assertThat(input.readLine()).isEqualTo("ACQUIRE");
            sendArtifact(connection);
            acknowledge(connection, input, "CLOSE");
          }
        },
        path -> {
          var source = LocalKindProtectedInstallationSource.withLatePin(path);
          assertThatThrownBy(source::acquireCurrent)
              .isInstanceOf(RegistryUnavailableException.class)
              .hasRootCauseInstanceOf(NoSuchFileException.class);
          Path pin = runDir.resolve("expected-digest");
          Files.writeString(pin, PIN + "\n");
          Files.setPosixFilePermissions(pin, PosixFilePermissions.fromString(permissions));
          try (var held = source.acquireCurrent()) {
            assertThat(held.exactArtifactBytes()).isEqualTo(ARTIFACT);
          }
          Path replacement = runDir.resolve("expected-digest.next");
          Files.writeString(replacement, "sha256:" + "f".repeat(64) + "\n");
          Files.setPosixFilePermissions(replacement, PosixFilePermissions.fromString(permissions));
          Files.move(
              replacement,
              pin,
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
          assertThatThrownBy(source::acquireCurrent)
              .isInstanceOf(RegistryUnavailableException.class)
              .hasRootCauseMessage("Artifact pin changed after acquisition");
        });
  }

  @Test
  void silentAcquisitionTimesOutAndReleasesTheScope() throws Exception {
    runWithOwner(
        server -> {
          try (var connection = server.accept()) {
            var input = input(connection);
            assertThat(input.readLine()).isEqualTo("ACQUIRE");
            // Stay connected without replying until the client closes the timed-out exchange.
            assertThat(input.readLine()).isNull();
          }
          serveHealthyReplacement(server);
        },
        path -> {
          var source = new LocalKindProtectedInstallationSource(path, PIN);
          assertThatThrownBy(source::acquireCurrent)
              .isInstanceOf(RegistryUnavailableException.class)
              .hasRootCauseMessage("Owner exchange timed out or was interrupted");
          assertHealthyReplacement(source);
        });
  }

  @ParameterizedTest
  @MethodSource("invalidAcquisitionReplies")
  void rejectsInvalidLengthTruncationAndWrongDigest(String reply, String reason) throws Exception {
    runWithOwner(
        server -> {
          try (var connection = server.accept()) {
            assertThat(input(connection).readLine()).isEqualTo("ACQUIRE");
            send(connection, reply);
          }
          serveHealthyReplacement(server);
        },
        path -> {
          var source = new LocalKindProtectedInstallationSource(path, PIN);
          assertThatThrownBy(source::acquireCurrent)
              .isInstanceOf(RegistryUnavailableException.class)
              .hasRootCauseMessage(reason);
          assertHealthyReplacement(source);
        });
  }

  private static Stream<Arguments> invalidAcquisitionReplies() {
    return Stream.of(
        Arguments.of("OK\n", "Invalid acquisition acknowledgement"),
        Arguments.of("OK 4194305\n", "Fixture lease record exceeds its parser byte limit"),
        Arguments.of("OK 2\nx", "Owner closed the connection during an exchange"),
        Arguments.of("OK 1\nx", "Artifact digest differs from the required pin"));
  }

  @Test
  void disconnectFailsCurrencyAndInvalidatesTheHold() throws Exception {
    runWithOwner(
        server -> {
          try (var connection = server.accept()) {
            var input = input(connection);
            assertThat(input.readLine()).isEqualTo("ACQUIRE");
            sendArtifact(connection);
            readScopedCommand(input, "CURRENT");
          }
          serveHealthyReplacement(server);
        },
        path -> {
          var source = new LocalKindProtectedInstallationSource(path, PIN);
          try (var held = source.acquireCurrent()) {
            assertThatThrownBy(held::requireCurrent)
                .isInstanceOf(RegistryUnavailableException.class);
            assertThatThrownBy(held::exactArtifactBytes)
                .isInstanceOf(RegistryUnavailableException.class);
            assertHealthyReplacement(source);
          }
        });
  }

  @Test
  void invalidCloseAcknowledgementFails() throws Exception {
    runWithOwner(
        server -> {
          try (var connection = server.accept()) {
            var input = input(connection);
            assertThat(input.readLine()).isEqualTo("ACQUIRE");
            sendArtifact(connection);
            readScopedCommand(input, "CLOSE");
            send(connection, "ERROR\n");
            assertThat(input.readLine()).isNull();
          }
          serveHealthyReplacement(server);
        },
        path -> {
          var source = new LocalKindProtectedInstallationSource(path, PIN);
          var held = source.acquireCurrent();
          assertThatThrownBy(held::close).isInstanceOf(RegistryUnavailableException.class);
          assertThatThrownBy(held::exactArtifactBytes)
              .isInstanceOf(RegistryUnavailableException.class);
          assertHealthyReplacement(source);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"CURRENT", "CLOSE"})
  void rejectsWrongChallengeAcknowledgementAndReleasesTheScope(String command) throws Exception {
    runWithOwner(
        server -> {
          try (var connection = server.accept()) {
            var input = input(connection);
            assertThat(input.readLine()).isEqualTo("ACQUIRE");
            sendArtifact(connection);
            String challenge = readScopedCommand(input, command);
            int last = challenge.length() - 1;
            char otherDigit = challenge.charAt(last) == '0' ? '1' : '0';
            send(connection, "OK " + challenge.substring(0, last) + otherDigit + "\n");
            assertThat(input.readLine()).isNull();
          }
          serveHealthyReplacement(server);
        },
        path -> {
          var source = new LocalKindProtectedInstallationSource(path, PIN);
          try (var held = source.acquireCurrent()) {
            assertThatThrownBy(
                    () -> {
                      if ("CURRENT".equals(command)) {
                        held.requireCurrent();
                      } else {
                        held.close();
                      }
                    })
                .isInstanceOf(RegistryUnavailableException.class)
                .hasRootCauseMessage("Invalid hold acknowledgement");
            assertThatThrownBy(held::exactArtifactBytes)
                .isInstanceOf(RegistryUnavailableException.class)
                .hasRootCauseMessage("Local owner hold is closed");
            try (var replacement = source.acquireCurrent()) {
              assertThatThrownBy(held::requireCurrent)
                  .isInstanceOf(RegistryUnavailableException.class)
                  .hasRootCauseMessage("Local owner hold is closed");
              assertThatThrownBy(source::acquireCurrent)
                  .isInstanceOf(RegistryUnavailableException.class)
                  .hasMessage("Local owner hold is busy");
              held.close();
              assertThatThrownBy(source::acquireCurrent)
                  .isInstanceOf(RegistryUnavailableException.class)
                  .hasMessage("Local owner hold is busy");
              assertThat(replacement.exactArtifactBytes()).isEqualTo(ARTIFACT);
              replacement.requireCurrent();
            }
          }
        });
  }

  private static String readScopedCommand(BufferedReader input, String command) throws IOException {
    String line = input.readLine();
    assertThat(line).matches(command + " [0-9a-f]{32}");
    return line;
  }

  private static void acknowledge(SocketChannel connection, BufferedReader input, String command)
      throws IOException {
    send(connection, "OK " + readScopedCommand(input, command) + "\n");
  }

  private static void serveHealthyReplacement(ServerSocketChannel server) throws IOException {
    try (var connection = server.accept()) {
      var input = input(connection);
      assertThat(input.readLine()).isEqualTo("ACQUIRE");
      sendArtifact(connection);
      acknowledge(connection, input, "CURRENT");
      acknowledge(connection, input, "CLOSE");
      assertThat(input.readLine()).isNull();
    }
  }

  private static void assertHealthyReplacement(LocalKindProtectedInstallationSource source) {
    try (var held = source.acquireCurrent()) {
      assertThat(held.exactArtifactBytes()).isEqualTo(ARTIFACT);
      held.requireCurrent();
    }
  }

  @Test
  void rejectsSymlinksAndNonprivateSocketDirectories() throws Exception {
    Path path = runDir.resolve("owner.sock");
    try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      server.bind(UnixDomainSocketAddress.of(path));
      Path alias = Files.createSymbolicLink(runDir.resolve("alias.sock"), path);
      assertThatThrownBy(new LocalKindProtectedInstallationSource(alias, PIN)::acquireCurrent)
          .isInstanceOf(RegistryUnavailableException.class)
          .hasRootCauseMessage(
              "Owner socket requires a private same-user run directory and socket");
      Path dirAlias = Files.createSymbolicLink(runDir.resolve("dir-alias"), runDir);
      assertThatThrownBy(
              new LocalKindProtectedInstallationSource(dirAlias.resolve("owner.sock"), PIN)
                  ::acquireCurrent)
          .isInstanceOf(RegistryUnavailableException.class)
          .hasRootCauseMessage("Owner socket requires a directory without symlink traversal");
      Files.setPosixFilePermissions(runDir, PosixFilePermissions.fromString("rwxr-x---"));
      assertThatThrownBy(new LocalKindProtectedInstallationSource(path, PIN)::acquireCurrent)
          .isInstanceOf(RegistryUnavailableException.class)
          .hasRootCauseMessage(
              "Owner socket requires a private same-user run directory and socket");
    }
  }

  private void runWithOwner(Owner owner, Client client) throws Exception {
    Path path = runDir.resolve("owner.sock");
    try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      server.bind(UnixDomainSocketAddress.of(path));
      var executor = Executors.newVirtualThreadPerTaskExecutor();
      var exchanges = new ExecutorCompletionService<Void>(executor);
      var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      var ownerCompleted =
          exchanges.submit(() -> {
            owner.run(server);
            return null;
          });
      var clientCompleted =
          exchanges.submit(() -> {
            client.run(path);
            return null;
          });
      try {
        for (int i = 0; i < 2; i++) {
          var completed = exchanges.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
          if (completed == null) {
            throw new AssertionError("Owner/client exchanges exceeded the shared test deadline");
          }
          completed.get();
        }
      } finally {
        clientCompleted.cancel(true);
        ownerCompleted.cancel(true);
        try {
          server.close();
        } finally {
          executor.shutdownNow();
          assertThat(executor.awaitTermination(2, TimeUnit.SECONDS))
              .as("owner/client callbacks terminated after interruption and listener close")
              .isTrue();
        }
      }
    }
  }

  private static BufferedReader input(SocketChannel connection) {
    return new BufferedReader(new InputStreamReader(Channels.newInputStream(connection), US_ASCII));
  }

  private static void sendArtifact(SocketChannel connection) throws IOException {
    send(connection, "OK " + ARTIFACT.length + "\n");
    Channels.newOutputStream(connection).write(ARTIFACT);
  }

  private static void send(SocketChannel connection, String message) throws IOException {
    Channels.newOutputStream(connection).write(message.getBytes(US_ASCII));
  }

  @FunctionalInterface
  private interface Owner {
    void run(ServerSocketChannel server) throws IOException;
  }

  @FunctionalInterface
  private interface Client {
    void run(Path path) throws Exception;
  }
}
