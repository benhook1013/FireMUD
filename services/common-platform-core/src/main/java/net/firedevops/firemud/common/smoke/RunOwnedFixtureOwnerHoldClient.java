package net.firedevops.firemud.common.smoke;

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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import jdk.net.ExtendedSocketOptions;

/** Private fixture transport for a lease held by an independent installation owner. */
public final class RunOwnedFixtureOwnerHoldClient {
  private static final Duration DEFAULT_EXCHANGE_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration MAX_EXCHANGE_TIMEOUT = Duration.ofSeconds(10);

  private final Path socket;
  private final Path digestFile;
  private final int maxRecordBytes;
  private final Duration exchangeTimeout;
  private String expectedDigest;

  public RunOwnedFixtureOwnerHoldClient(Path socket, String expectedDigest, int maxRecordBytes) {
    this(socket, expectedDigest, maxRecordBytes, false, DEFAULT_EXCHANGE_TIMEOUT);
  }

  public static RunOwnedFixtureOwnerHoldClient withLatePin(Path socket, int maxRecordBytes) {
    return withLatePin(socket, maxRecordBytes, DEFAULT_EXCHANGE_TIMEOUT);
  }

  public static RunOwnedFixtureOwnerHoldClient withLatePin(
      Path socket, int maxRecordBytes, Duration exchangeTimeout) {
    return new RunOwnedFixtureOwnerHoldClient(socket, null, maxRecordBytes, true, exchangeTimeout);
  }

  private RunOwnedFixtureOwnerHoldClient(
      Path socket,
      String expectedDigest,
      int maxRecordBytes,
      boolean latePin,
      Duration exchangeTimeout) {
    if (socket == null || !socket.isAbsolute() || !socket.equals(socket.normalize())) {
      throw new IllegalArgumentException(
          "An explicit, normalized absolute owner socket is required");
    }
    if (!latePin && (expectedDigest == null || !expectedDigest.matches("sha256:[0-9a-f]{64}"))) {
      throw new IllegalArgumentException("An exact SHA-256 artifact pin is required");
    }
    if (maxRecordBytes < 1) {
      throw new IllegalArgumentException("A bounded fixture lease record is required");
    }
    if (exchangeTimeout == null
        || exchangeTimeout.isZero()
        || exchangeTimeout.isNegative()
        || exchangeTimeout.compareTo(MAX_EXCHANGE_TIMEOUT) > 0) {
      throw new IllegalArgumentException("A bounded fixture owner exchange timeout is required");
    }
    this.maxRecordBytes = maxRecordBytes;
    this.exchangeTimeout = exchangeTimeout;
    this.socket = socket;
    this.digestFile = latePin ? socket.resolveSibling("expected-digest") : null;
    this.expectedDigest = expectedDigest;
  }

  public HeldRecord acquire() throws IOException {
    try {
      UserPrincipal owner = checkSocket();
      String pin = requireExpectedDigest(owner);
      var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
      boolean acquired = false;
      try {
        channel.configureBlocking(false);
        byte[] artifact;
        try (var exchange = new Exchange(channel, exchangeTimeout)) {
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
          if (size > maxRecordBytes) {
            throw new IOException("Fixture lease record exceeds its parser byte limit");
          }
          artifact = exchange.read(size);
          if (!pin.equals(sha256(artifact))) {
            throw new IOException("Artifact digest differs from the required pin");
          }
        }
        var held = new HeldRecord(channel, artifact, exchangeTimeout);
        acquired = true;
        return held;
      } finally {
        if (!acquired) {
          channel.close();
        }
      }
    } catch (UnsupportedOperationException failure) {
      throw new IOException("Private fixture Unix socket unavailable", failure);
    }
  }

  /** Sends the exact closed-scope completion and distinguishes a refusal from lost transport. */
  public boolean acknowledgeIssuerCompletion(String exactFields) throws IOException {
    if (exactFields == null || exactFields.length() > 768 || !exactFields.matches("[a-z0-9: -]+")) {
      throw new IOException("Invalid issuer completion fields");
    }
    UserPrincipal owner = checkSocket();
    requireExpectedDigest(owner);
    try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
      channel.configureBlocking(false);
      try (var exchange = new Exchange(channel, exchangeTimeout)) {
        if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
          while (!channel.finishConnect()) {
            exchange.await(SelectionKey.OP_CONNECT);
          }
        }
        if (!owner.equals(channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user())) {
          throw new IOException("Owner socket peer belongs to another user");
        }
        exchange.send("ISSUER-COMPLETE " + exactFields + "\n");
        return switch (exchange.readLine(32)) {
          case "OK ISSUER-COMPLETE" -> true;
          case "UNAVAILABLE" -> false;
          default -> throw new IOException("Invalid issuer completion acknowledgement");
        };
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

  private static String sha256(byte[] exactBytes) throws IOException {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(exactBytes));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IOException("Fixture lease digest is unavailable", unavailable);
    }
  }

  /** One acquired scope. The owner retains exclusion until the acknowledgement or quarantine. */
  public static final class HeldRecord implements AutoCloseable {
    private final SocketChannel channel;
    private final byte[] exactBytes;
    private final Duration exchangeTimeout;
    private boolean closed;
    private String confirmedCloseChallenge;

    private HeldRecord(SocketChannel channel, byte[] exactBytes, Duration exchangeTimeout) {
      this.channel = channel;
      this.exactBytes = exactBytes;
      this.exchangeTimeout = exchangeTimeout;
    }

    public synchronized byte[] exactRecordBytes() throws IOException {
      checkOpen();
      return exactBytes.clone();
    }

    public synchronized void requireCurrent() throws IOException {
      requireCurrent(exchangeTimeout);
    }

    /** Require the same owner acknowledgement within this caller's remaining exchange budget. */
    public synchronized void requireCurrent(Duration remaining) throws IOException {
      checkOpen();
      Duration timeout = boundedCurrentTimeout(exchangeTimeout, remaining);
      try {
        acknowledge(channel, "CURRENT", timeout);
      } catch (IOException failure) {
        closed = true;
        try {
          channel.close();
        } catch (IOException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
    }

    @Override
    public synchronized void close() throws IOException {
      if (closed) {
        return;
      }
      closed = true;
      try (SocketChannel connection = channel) {
        confirmedCloseChallenge = acknowledge(connection, "CLOSE", exchangeTimeout);
      }
    }

    /** The exact CLOSE challenge is available only after its successful acknowledgement. */
    public synchronized String confirmedCloseChallenge() throws IOException {
      if (confirmedCloseChallenge == null) {
        throw new IOException("Local owner hold did not confirm CLOSE");
      }
      return confirmedCloseChallenge;
    }

    private void checkOpen() throws IOException {
      if (closed) {
        throw new IOException("Local owner hold is closed");
      }
    }

    private String acknowledge(SocketChannel channel, String command, Duration timeout)
        throws IOException {
      try (var exchange = new Exchange(channel, timeout)) {
        String exchangeId = UUID.randomUUID().toString().replace("-", "");
        String challenge = command + " " + exchangeId;
        exchange.send(challenge + "\n");
        if (!exchange.readLine(44).equals("OK " + challenge)) {
          throw new IOException("Invalid hold acknowledgement");
        }
        return exchangeId;
      }
    }
  }

  static Duration boundedCurrentTimeout(Duration configured, Duration remaining)
      throws IOException {
    if (remaining == null || remaining.isZero() || remaining.isNegative()) {
      throw new IOException("Owner current exchange requires a positive remaining budget");
    }
    return remaining.compareTo(configured) < 0 ? remaining : configured;
  }

  private static final class Exchange implements AutoCloseable {
    private final SocketChannel channel;
    private final Selector selector;
    private final long deadline;

    private Exchange(SocketChannel channel, Duration exchangeTimeout) throws IOException {
      this.channel = channel;
      this.deadline = System.nanoTime() + exchangeTimeout.toNanos();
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
      remainingNanos();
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
