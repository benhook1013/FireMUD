package net.firedevops.firemud.common.firstwalk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Bounded reads below one mounted directory. Kubernetes' own links inside the mount are fine. */
final class FirstWalkFiles {
  private FirstWalkFiles() {}

  /** Resolves a file whose real location is still inside the mounted directory. */
  static Path require(Path root, String directory, String name) {
    try {
      var mount = root.resolve(directory);
      if (!Files.isDirectory(mount, LinkOption.NOFOLLOW_LINKS)) throw refused(directory, name);
      var file = mount.resolve(name).toRealPath();
      if (!file.startsWith(mount.toRealPath()) || !Files.isRegularFile(file)) {
        throw refused(directory, name);
      }
      return file;
    } catch (IOException unreadable) {
      throw refused(directory, name);
    }
  }

  static byte[] read(Path root, String directory, String name, int maximumBytes) {
    try (var input = Files.newInputStream(require(root, directory, name))) {
      var bytes = input.readNBytes(maximumBytes + 1);
      if (bytes.length == 0 || bytes.length > maximumBytes) throw refused(directory, name);
      return bytes;
    } catch (IOException unreadable) {
      throw refused(directory, name);
    }
  }

  /** Names the mounted path only, never its content. */
  private static IllegalStateException refused(String directory, String name) {
    return new IllegalStateException(
        "First-walk file "
            + directory
            + "/"
            + name
            + " is missing, too large or outside its mount");
  }
}
