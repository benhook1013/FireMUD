package integration.net.firedevops.firemud.accountservice.repository;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Loopback PostgreSQL relay. Drop replies to a chosen command without closing the client socket.
 */
final class IssuerReadRelay implements AutoCloseable {
  private static final int CANCEL_REQUEST = (1234 << 16) | 5678;
  private final ServerSocket listener;
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final AtomicReference<IOException> failure = new AtomicReference<>();
  private final CountDownLatch stalled;
  private final CountDownLatch disconnected;
  private final String command;
  private final boolean stallCancel;
  private final AtomicBoolean cancelDisconnected = new AtomicBoolean();
  private volatile boolean enabled = true;

  IssuerReadRelay(URI database, String command, int readers, boolean stallCancel)
      throws IOException {
    this.command = command;
    this.stallCancel = stallCancel;
    stalled = new CountDownLatch(readers);
    disconnected = new CountDownLatch(readers);
    listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
    var upstream = new InetSocketAddress(database.getHost(), database.getPort());
    workers.execute(() -> {
      try {
        while (!listener.isClosed()) {
          var client = listener.accept();
          workers.execute(() -> forward(client, upstream));
        }
      } catch (IOException e) {
        if (!listener.isClosed()) failure.compareAndSet(null, e);
      }
    });
  }

  String jdbcUrl(URI database) {
    // Only the private test connection uses plaintext so we can identify PostgreSQL messages.
    return "jdbc:postgresql://127.0.0.1:"
        + listener.getLocalPort()
        + database.getRawPath()
        + "?"
        + database.getRawQuery()
        + "&sslmode=disable&gssEncMode=disable";
  }

  boolean awaitStalls() throws InterruptedException {
    return stalled.await(4, TimeUnit.SECONDS);
  }

  long remainingStalls() {
    return stalled.getCount();
  }

  boolean clientsDisconnected() {
    return disconnected.getCount() == 0;
  }

  boolean silentCancelDisconnected() {
    return cancelDisconnected.get();
  }

  void resume() {
    if (failure.get() != null) throw new AssertionError("PostgreSQL relay failed", failure.get());
    enabled = false;
  }

  private void forward(Socket client, InetSocketAddress upstream) {
    var silent = new AtomicBoolean();
    try (client;
        var server = new Socket()) {
      server.connect(upstream, 3_000);
      server.setTcpNoDelay(true);
      client.setTcpNoDelay(true);
      var input = new DataInputStream(client.getInputStream());
      var output = new DataOutputStream(server.getOutputStream());
      // Startup has no type byte. Parse and Query carry the SQL text.
      boolean startup = true;
      while (true) {
        int type = startup ? 0 : input.read();
        if (type < 0) {
          if (silent.get()) disconnected.countDown();
          return;
        }
        int size = input.readInt();
        if (size < Integer.BYTES || size > 1_048_576) throw new IOException("Invalid frame");
        byte[] payload = new byte[size - Integer.BYTES];
        input.readFully(payload);
        if (startup) {
          // CancelRequest has a variable-length key. Identify it by its startup code only.
          if (enabled
              && stallCancel
              && payload.length >= Integer.BYTES
              && ByteBuffer.wrap(payload).getInt() == CANCEL_REQUEST) {
            // Accept the whole cancel packet but never send a reply or EOF. The driver must
            // give up and close its side without the relay or PostgreSQL helping it.
            if (input.read() != -1) throw new IOException("Unexpected data after CancelRequest");
            cancelDisconnected.set(true);
            return;
          }
          workers.execute(() -> returnReplies(server, client, silent));
        }
        if (silent.get() && type == 'X') continue;
        if (enabled
            && (type == 'P' || type == 'Q')
            && new String(payload, StandardCharsets.UTF_8).contains(command)) {
          silent.set(true);
        }
        if (!startup) output.writeByte(type);
        output.writeInt(size);
        output.write(payload);
        startup = false;
      }
    } catch (IOException e) {
      if (!listener.isClosed()) failure.compareAndSet(null, e);
    }
  }

  private void returnReplies(Socket server, Socket client, AtomicBoolean silent) {
    try {
      var input = server.getInputStream();
      var output = client.getOutputStream();
      byte[] bytes = new byte[8192];
      boolean dropped = false;
      int count;
      while ((count = input.read(bytes)) >= 0) {
        if (!silent.get()) {
          output.write(bytes, 0, count);
        } else if (!dropped) {
          dropped = true;
          stalled.countDown();
        }
      }
      // A normal CancelRequest has no response bytes. Forward the server's EOF itself.
      if (!silent.get() && !client.isClosed()) client.shutdownOutput();
    } catch (IOException e) {
      // PostgreSQL may end the transaction before the driver's own read deadline.
      if (!silent.get() && !client.isClosed() && !listener.isClosed()) {
        failure.compareAndSet(null, e);
      }
    }
  }

  @Override
  public void close() throws IOException {
    try {
      listener.close();
    } finally {
      workers.shutdownNow();
      workers.close();
    }
  }
}
