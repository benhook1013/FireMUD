package net.firedevops.firemud.common.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.springframework.context.support.GenericApplicationContext;

/**
 * One service's copy of Account's public keys, laid out in a test directory as the kubelet projects
 * it. The real source reads it; only its fixed path under {@code /var/run} is replaced.
 */
public final class FirstWalkPublicJwksMount {
  private FirstWalkPublicJwksMount() {}

  public static void project(Path directory, byte[] publicJwks) throws IOException {
    var version = Files.createDirectories(directory.resolve("..version1"));
    var file = Files.write(version.resolve("jwks.json"), publicJwks);
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
    Files.setPosixFilePermissions(version, PosixFilePermissions.fromString("rwxr-xr-x"));
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r--r--"));
    Files.createSymbolicLink(directory.resolve("..data"), Path.of("..version1"));
    Files.createSymbolicLink(directory.resolve("jwks.json"), Path.of("..data/jwks.json"));
  }

  public static void use(GenericApplicationContext gameSession, Path directory, String namespace) {
    gameSession.registerBean(
        "gameSessionAccountPublicJwksSource",
        MountedAccountPublicJwksSource.class,
        () -> source(gameSession.getBean(AccountPublicJwksReadClient.class), directory, namespace));
  }

  public static MountedAccountPublicJwksSource source(
      AccountPublicJwksReadClient account, Path directory, String namespace) {
    return new MountedAccountPublicJwksSource(
        account::readCurrent,
        new ProtectedAccountPublicJwksProjection(directory.resolve("jwks.json"), owner(directory)),
        namespace);
  }

  private static long owner(Path directory) {
    try {
      return ((Number) Files.getAttribute(directory, "unix:uid", LinkOption.NOFOLLOW_LINKS))
          .longValue();
    } catch (IOException unreadable) {
      throw new java.io.UncheckedIOException(unreadable);
    }
  }
}
