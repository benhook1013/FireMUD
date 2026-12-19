package net.firedevops.firemud.worldmanagement.tenant;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import jdk.net.ExtendedSocketOptions;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.HeldInstallation;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.ProtectedInstallationSource;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;

/** Local qualification transport. The run owner independently establishes and holds custody. */
final class LocalKindProtectedInstallationSource implements ProtectedInstallationSource {
  private static final Duration EXCHANGE_TIMEOUT = Duration.ofSeconds(5);

  private final Semaphore openScope = new Semaphore(1);
  private final Path socket;
  private final Path digestFile;
  private String expectedDigest;

  LocalKindProtectedInstallationSource(Path socket, String expectedDigest) {
    this(socket, expectedDigest, false);
  }

  static LocalKindProtectedInstallationSource withLatePin(Path socket) {
    return new LocalKindProtectedInstallationSource(socket, null, true);
  }

  private LocalKindProtectedInstallationSource(
      Path socket, String expectedDigest, boolean latePin) {
    if (socket == null || !socket.isAbsolute() || !socket.equals(socket.normalize())) {
      throw new IllegalArgumentException(
          "An explicit, normalized absolute owner socket is required");
    }
    if (!latePin && (expectedDigest == null || !expectedDigest.matches("sha256:[0-9a-f]{64}"))) {
      throw new IllegalArgumentException("An exact SHA-256 artifact pin is required");
    }
    this.socket = socket;
    this.digestFile = latePin ? socket.resolveSibling("expected-digest") : null;
    this.expectedDigest = expectedDigest;
  }

  @Override
  public HeldInstallation acquireCurrent() {
    // The owner services one scope at a time; a busy read must never enter its socket queue.
    if (!openScope.tryAcquire()) {
      throw new RegistryUnavailableException("Local owner hold is busy");
    }
    boolean transferred = false;
    try {
      UserPrincipal owner = checkSocket();
      String pin = requireExpectedDigest(owner);
      var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
      boolean acquired = false;
      try {
        channel.configureBlocking(false);
        byte[] artifact;
        try (var exchange = new Exchange(channel)) {
          if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
            while (!channel.finishConnect()) {
              exchange.await(SelectionKey.OP_CONNECT);
            }
          }
          if (!owner.equals(channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user())) {
            throw new IOException("Owner socket peer belongs to another user");
          }
          exchange.send("ACQUIRE\n");
          String response = exchange.readLine();
          if (!response.matches("OK [1-9][0-9]{0,6}")) {
            throw new IOException("Invalid acquisition acknowledgement");
          }
          int size = Integer.parseInt(response.substring(3));
          if (size > WorldRuntimeInstallationArtifact.MAX_BYTES) {
            throw new IOException("Artifact exceeds the World parser byte limit");
          }
          artifact = exchange.read(size);
          if (!pin.equals(WorldRuntimeFamilyCatalog.sha256(artifact))) {
            throw new IOException("Artifact digest differs from the required pin");
          }
        }
        var held = new SocketHold(channel, artifact, openScope);
        acquired = true;
        transferred = true;
        return held;
      } finally {
        if (!acquired) {
          channel.close();
        }
      }
    } catch (IOException | UnsupportedOperationException failure) {
      throw unavailable("acquire", failure);
    } finally {
      if (!transferred) {
        openScope.release();
      }
    }
  }

  private synchronized String requireExpectedDigest(UserPrincipal owner) throws IOException {
    if (digestFile == null) {
      return expectedDigest;
    }
    var attributes = Files.readAttributes(digestFile, PosixFileAttributes.class, NOFOLLOW_LINKS);
    if (!attributes.isRegularFile()
        || !owner.equals(attributes.owner())
        || !Set.of(
                PosixFilePermissions.fromString("r--------"),
                PosixFilePermissions.fromString("rw-------"))
            .contains(attributes.permissions())) {
      throw new IOException("Artifact pin requires a private same-owner regular file");
    }
    String record;
    try (var input =
        Channels.newInputStream(
            Files.newByteChannel(digestFile, StandardOpenOption.READ, NOFOLLOW_LINKS))) {
      record = new String(input.readNBytes(73), US_ASCII);
    }
    if (!record.matches("sha256:[0-9a-f]{64}\\n")) {
      throw new IOException("Invalid artifact pin record");
    }
    String pin = record.substring(0, record.length() - 1);
    if (expectedDigest != null && !expectedDigest.equals(pin)) {
      throw new IOException("Artifact pin changed after acquisition");
    }
    expectedDigest = pin;
    return pin;
  }

  private UserPrincipal checkSocket() throws IOException {
    Path runDir = socket.getParent();
    if (runDir == null || !runDir.equals(runDir.toRealPath())) {
      throw new IOException("Owner socket requires a directory without symlink traversal");
    }
    var directory = Files.readAttributes(runDir, PosixFileAttributes.class, NOFOLLOW_LINKS);
    var entry = Files.readAttributes(socket, PosixFileAttributes.class, NOFOLLOW_LINKS);
    var self = Files.getOwner(Path.of("/proc/self"));
    // POSIX file attributes alone cannot distinguish a Unix socket from a FIFO or device.
    int mode = (int) Files.getAttribute(socket, "unix:mode", NOFOLLOW_LINKS);
    if (!directory.isDirectory()
        || !directory.permissions().equals(PosixFilePermissions.fromString("rwx------"))
        || !self.equals(directory.owner())
        || !self.equals(entry.owner())
        || (mode & 0170000) != 0140000) {
      throw new IOException("Owner socket requires a private same-user run directory and socket");
    }
    return self;
  }

  private static RegistryUnavailableException unavailable(String action, Exception failure) {
    var exception = new RegistryUnavailableException("Local owner hold failed to " + action);
    exception.initCause(failure);
    return exception;
  }

  private static final class SocketHold implements HeldInstallation {
    private final SocketChannel channel;
    private final byte[] artifact;
    private final Semaphore openScope;
    private boolean closed;

    private SocketHold(SocketChannel channel, byte[] artifact, Semaphore openScope) {
      this.channel = channel;
      this.artifact = artifact;
      this.openScope = openScope;
    }

    @Override
    public synchronized byte[] exactArtifactBytes() {
      checkOpen();
      return artifact.clone();
    }

    @Override
    public synchronized void requireCurrent() {
      checkOpen();
      try {
        acknowledge(channel, "CURRENT");
      } catch (IOException failure) {
        closed = true;
        try {
          channel.close();
        } catch (IOException closeFailure) {
          failure.addSuppressed(closeFailure);
        } finally {
          openScope.release();
        }
        throw unavailable("verify currency", failure);
      }
    }

    @Override
    public synchronized void close() {
      if (closed) {
        return;
      }
      closed = true;
      try (SocketChannel connection = channel) {
        acknowledge(connection, "CLOSE");
      } catch (IOException failure) {
        throw unavailable("acknowledge close", failure);
      } finally {
        openScope.release();
      }
    }

    private void checkOpen() {
      if (closed) {
        throw new RegistryUnavailableException("Local owner hold is closed");
      }
    }

    private static void acknowledge(SocketChannel channel, String command) throws IOException {
      try (var exchange = new Exchange(channel)) {
        String exchangeId = UUID.randomUUID().toString().replace("-", "");
        String challenge = command + " " + exchangeId;
        exchange.send(challenge + "\n");
        if (!exchange.readLine(44).equals("OK " + challenge)) {
          throw new IOException("Invalid hold acknowledgement");
        }
      }
    }
  }

  private static final class Exchange implements AutoCloseable {
    private final SocketChannel channel;
    private final Selector selector;
    private final long deadline = System.nanoTime() + EXCHANGE_TIMEOUT.toNanos();

    private Exchange(SocketChannel channel) throws IOException {
      this.channel = channel;
      this.selector = Selector.open();
    }

    private void send(String command) throws IOException {
      var buffer = ByteBuffer.wrap(command.getBytes(US_ASCII));
      while (buffer.hasRemaining()) {
        remainingNanos();
        if (channel.write(buffer) == 0) {
          await(SelectionKey.OP_WRITE);
        }
      }
    }

    private String readLine() throws IOException {
      return readLine(16);
    }

    private String readLine(int maxBytes) throws IOException {
      var response = new StringBuilder();
      var next = ByteBuffer.allocate(1);
      while (response.length() < maxBytes) {
        fill(next);
        int value = Byte.toUnsignedInt(next.get(0));
        if (value == '\n') {
          return response.toString();
        }
        if (value < ' ' || value > '~') {
          throw new IOException("Non-ASCII hold response");
        }
        response.append((char) value);
        next.clear();
      }
      throw new IOException("Overlong hold response");
    }

    private byte[] read(int size) throws IOException {
      var buffer = ByteBuffer.allocate(size);
      fill(buffer);
      return buffer.array();
    }

    private void fill(ByteBuffer buffer) throws IOException {
      while (buffer.hasRemaining()) {
        remainingNanos();
        int count = channel.read(buffer);
        if (count < 0) {
          throw new IOException("Owner closed the connection during an exchange");
        }
        if (count == 0) {
          await(SelectionKey.OP_READ);
        }
      }
    }

    private void await(int interest) throws IOException {
      channel.register(selector, interest);
      while (selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos()))) == 0) {
        // A selector can wake before the socket is ready.
      }
      selector.selectedKeys().clear();
    }

    private long remainingNanos() throws IOException {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
        throw new IOException("Owner exchange timed out or was interrupted");
      }
      return remaining;
    }

    @Override
    public void close() throws IOException {
      selector.close();
    }
  }
}
