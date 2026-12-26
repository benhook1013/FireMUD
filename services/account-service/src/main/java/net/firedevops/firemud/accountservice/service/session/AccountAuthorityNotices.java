package net.firedevops.firemud.accountservice.service.session;

import static net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository.NOTICE_CHANNEL;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import javax.sql.DataSource;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse.Kind;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;

/** One PostgreSQL listener. Only a watcher's own thread ever writes to its gRPC stream. */
public final class AccountAuthorityNotices implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(AccountAuthorityNotices.class);
  static final int MAX_WATCHERS = 64;
  private static final int BUFFER_SIZE = 256;
  private static final WatchAuthorityChangesResponse READY =
      WatchAuthorityChangesResponse.newBuilder().setKind(Kind.KIND_READY).build();

  private final DataSource unpooled;
  private final Object lock = new Object();
  private final Set<Watcher> watchers = new HashSet<>();
  private final Thread listener =
      Thread.ofVirtual().name("account-authority-listener").unstarted(this::listen);
  private boolean listening;
  private volatile boolean closed;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected data source is dedicated to this listener and never exposed.")
  public AccountAuthorityNotices(DataSource unpooled) {
    this.unpooled = unpooled;
  }

  public void start() {
    listener.start();
  }

  void watch(ServerCallStreamObserver<WatchAuthorityChangesResponse> stream) {
    synchronized (lock) {
      if (!closed && watchers.size() < MAX_WATCHERS) {
        var watcher = new Watcher(stream);
        stream.setOnCancelHandler(() -> watcher.finish(Status.CANCELLED));
        stream.setOnReadyHandler(watcher::wake);
        watchers.add(watcher);
        if (listening) watcher.offer(READY);
        watcher.writer.start();
        return;
      }
    }
    stream.onError((closed ? Status.UNAVAILABLE : Status.RESOURCE_EXHAUSTED).asRuntimeException());
  }

  int watcherCount() {
    synchronized (lock) {
      return watchers.size();
    }
  }

  private void listen() {
    while (!closed) {
      try (var connection = unpooled.getConnection();
          var statement = connection.createStatement()) {
        connection.setAutoCommit(true);
        connection.setClientInfo("ApplicationName", "account-authority-notices");
        var postgres = connection.unwrap(PGConnection.class);
        statement.execute("LISTEN " + NOTICE_CHANNEL);
        publish(READY);
        while (!closed) {
          var notifications = postgres.getNotifications(1000);
          if (notifications == null || notifications.length == 0) {
            // An idle connection also has to notice a lost peer.
            if (!connection.isValid(2)) break;
            continue;
          }
          for (var notification : notifications) {
            publish(change(notification.getParameter()));
          }
        }
      } catch (SQLException failure) {
        if (!closed)
          LOG.warn(
              "Reconnecting the Account authority listener, SQL state {}", failure.getSQLState());
      } finally {
        synchronized (lock) {
          listening = false;
        }
      }
      try {
        if (!closed) Thread.sleep(Duration.ofSeconds(1));
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private static WatchAuthorityChangesResponse change(String payload) {
    int separator = payload.indexOf('\n');
    // A malformed notification still prompts a check of all local sessions.
    if (separator < 1) return WatchAuthorityChangesResponse.getDefaultInstance();
    return WatchAuthorityChangesResponse.newBuilder()
        .setKind(Kind.KIND_CHANGE)
        .setOutboxSequence(payload.substring(0, separator))
        .setOutboxStreamKey(payload.substring(separator + 1))
        .build();
  }

  /** Registration, LISTEN and publication share an order, including across reconnects. */
  private void publish(WatchAuthorityChangesResponse notice) {
    synchronized (lock) {
      if (closed) return;
      if (notice.getKind() == Kind.KIND_READY) listening = true;
      for (var watcher : watchers) watcher.offer(notice);
    }
  }

  /** End long-lived calls before the gRPC server waits for graceful shutdown. */
  @EventListener(ContextClosedEvent.class)
  @Override
  public void close() {
    List<Watcher> stopping;
    synchronized (lock) {
      if (closed) return;
      closed = true;
      stopping = List.copyOf(watchers);
    }
    listener.interrupt();
    stopping.forEach(watcher -> watcher.finish(Status.OK));
    try {
      if (listener.isAlive()) listener.join(Duration.ofSeconds(5));
      for (var watcher : stopping) watcher.writer.join(Duration.ofSeconds(1));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private final class Watcher {
    private final ServerCallStreamObserver<WatchAuthorityChangesResponse> stream;
    private final ArrayBlockingQueue<WatchAuthorityChangesResponse> pending =
        new ArrayBlockingQueue<>(BUFFER_SIZE);
    private final Thread writer =
        Thread.ofVirtual().name("account-authority-watcher").unstarted(this::write);
    private final Semaphore signal = new Semaphore(0);
    private volatile Status terminal;

    private Watcher(ServerCallStreamObserver<WatchAuthorityChangesResponse> stream) {
      this.stream = stream;
    }

    private void wake() {
      if (signal.availablePermits() == 0) signal.release();
    }

    private void offer(WatchAuthorityChangesResponse notice) {
      if (terminal != null) return;
      if (pending.offer(notice)) wake();
      else finish(Status.RESOURCE_EXHAUSTED);
    }

    private void finish(Status status) {
      synchronized (lock) {
        if (terminal == null) terminal = status;
      }
      wake();
    }

    private void write() {
      try {
        while (terminal == null && !stream.isCancelled()) {
          var next = stream.isReady() ? pending.poll() : null;
          if (next == null) signal.acquireUninterruptibly();
          else stream.onNext(next);
        }
        var status = terminal;
        if (!stream.isCancelled() && status != null && status != Status.CANCELLED) {
          if (status.isOk()) stream.onCompleted();
          else stream.onError(status.asRuntimeException());
        }
      } finally {
        synchronized (lock) {
          watchers.remove(this);
        }
      }
    }
  }
}
