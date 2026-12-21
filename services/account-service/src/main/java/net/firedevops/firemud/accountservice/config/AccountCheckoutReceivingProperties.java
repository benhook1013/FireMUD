package net.firedevops.firemud.accountservice.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;

/** Explicit source selection for isolated receiving; never privacy or deployment qualification. */
public record AccountCheckoutReceivingProperties(
    String namespace,
    Path privateSignerRoot,
    Path publicSignerRoot,
    Path controlUiKeyringRoot,
    long sessionSafetyMarginMillis) {
  public AccountCheckoutReceivingProperties {
    if (!GrpcPeerIdentity.isValidNamespace(namespace) || sessionSafetyMarginMillis < 0L)
      throw new IllegalArgumentException("Explicit Account checkout sources required");
    privateSignerRoot = requirePath(privateSignerRoot);
    publicSignerRoot = requirePath(publicSignerRoot);
    controlUiKeyringRoot = requirePath(controlUiKeyringRoot);
    if (overlaps(controlUiKeyringRoot, privateSignerRoot)
        || overlaps(controlUiKeyringRoot, publicSignerRoot)) {
      throw new IllegalArgumentException("Dedicated control-ui custody must remain separate");
    }
    Path encryption =
        validateCustodyChild(
            controlUiKeyringRoot, "encryption", privateSignerRoot, publicSignerRoot);
    Path requestMac =
        validateCustodyChild(
            controlUiKeyringRoot, "request-mac", privateSignerRoot, publicSignerRoot);
    if (encryption != null && requestMac != null && overlaps(encryption, requestMac)) {
      throw new IllegalArgumentException("Control-ui custody directories must remain separate");
    }
  }

  private static Path validateCustodyChild(
      Path custody, String name, Path privateRoot, Path publicRoot) {
    Path child = custody.resolve(name);
    // An unmounted ring still fails closed when read. A present alias must
    // resolve within dedicated custody before either ring can be used.
    if (Files.notExists(child, LinkOption.NOFOLLOW_LINKS)) return null;
    Path effective = requirePath(child);
    if (!effective.startsWith(custody)
        || overlaps(effective, privateRoot)
        || overlaps(effective, publicRoot)
        || isSameDirectory(effective, custody)) {
      throw new IllegalArgumentException("Dedicated control-ui custody must remain separate");
    }
    return effective;
  }

  void requireSeparateGameplayKeyring(Path configuredGameplayRoot) {
    Path gameplayRoot = requirePath(configuredGameplayRoot);
    if (overlaps(controlUiKeyringRoot, gameplayRoot)) {
      throw new IllegalArgumentException("Dedicated control-ui custody must remain separate");
    }
    for (String ring : java.util.List.of("encryption", "request-mac")) {
      Path effective =
          validateCustodyChild(controlUiKeyringRoot, ring, privateSignerRoot, publicSignerRoot);
      if (effective != null && overlaps(effective, gameplayRoot)) {
        throw new IllegalArgumentException("Dedicated control-ui custody must remain separate");
      }
    }
  }

  public String gatewayPeerUri() {
    return "spiffe://firemud/ns/" + namespace + "/sa/spring-cloud-gateway";
  }

  private static boolean isSameDirectory(Path left, Path right) {
    try {
      return Files.isSameFile(left, right);
    } catch (IOException | SecurityException unavailable) {
      throw new IllegalArgumentException("Protected Account source root identity is unavailable");
    }
  }

  private static boolean overlaps(Path custody, Path signer) {
    if (custody.startsWith(signer) || signer.startsWith(custody)) return true;
    try {
      // Resolved paths can still be different aliases for the same mounted directory.
      return sameDirectoryInAncestors(custody, signer) || sameDirectoryInAncestors(signer, custody);
    } catch (IOException | SecurityException unavailable) {
      throw new IllegalArgumentException("Protected Account source root identity is unavailable");
    }
  }

  private static boolean sameDirectoryInAncestors(Path root, Path leaf) throws IOException {
    for (Path candidate = leaf; candidate != null; candidate = candidate.getParent()) {
      if (Files.isSameFile(root, candidate)) return true;
    }
    return false;
  }

  private static Path requirePath(Path path) {
    if (path == null || !path.isAbsolute() || !path.equals(path.normalize())) {
      throw new IllegalArgumentException(
          "Explicit absolute protected Account source paths required");
    }
    try {
      Path real = path.toRealPath();
      if (!Files.isDirectory(real)) {
        throw new IllegalArgumentException(
            "Protected Account source roots must be mounted directories");
      }
      return real;
    } catch (IOException | SecurityException unavailable) {
      throw new IllegalArgumentException("Protected Account source roots must resolve physically");
    }
  }
}
