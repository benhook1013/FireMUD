package net.firedevops.firemud.common.firstwalk;

import io.grpc.Server;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;

/**
 * One service's private first-walk listeners and everything opened for them. All are composed
 * before any starts; if one cannot be composed or bound, everything opened is closed again.
 */
public final class FirstWalkListeners implements AutoCloseable {
  private final List<Server> servers = new ArrayList<>();
  private final List<AutoCloseable> owned = new ArrayList<>();
  private final Object lock = new Object();
  private boolean started;
  private boolean closed;

  private FirstWalkListeners() {}

  /** Composes and starts every listener. */
  public static FirstWalkListeners start(Composition composition) throws IOException {
    var listeners = compose(composition);
    listeners.start();
    return listeners;
  }

  /** Composes every listener without binding one, for an owner that must first become active. */
  public static FirstWalkListeners compose(Composition composition) throws IOException {
    var listeners = new FirstWalkListeners();
    try {
      composition.compose(listeners);
      if (listeners.servers.isEmpty()) {
        throw new IllegalStateException("First walk needs at least one private listener");
      }
      return listeners;
    } catch (IOException | RuntimeException failure) {
      listeners.closeAfter(failure);
      throw failure;
    }
  }

  /** Binds every composed listener once. */
  public void start() throws IOException {
    synchronized (lock) {
      if (closed || started) throw new IllegalStateException("First-walk listeners start once");
      try {
        for (var server : servers) server.start();
        started = true;
      } catch (IOException | RuntimeException failure) {
        closeAfter(failure);
        throw failure;
      }
    }
  }

  private void closeAfter(Exception failure) {
    try {
      close();
    } catch (IOException cleanup) {
      failure.addSuppressed(cleanup);
    }
  }

  /** Adds one unstarted server. */
  public void add(Server server) {
    servers.add(Objects.requireNonNull(server, "server"));
  }

  /** Adds one unstarted listener together with its own clients. */
  public void add(OrdinaryDevPrivateListener listener) {
    owned.add(listener);
    servers.add(listener.server());
  }

  /**
   * Keeps a client, channel or factory open until every server has stopped, or for at most five
   * seconds in all after their calls were cancelled: a stuck call must not hold up the shutdown.
   */
  public <T extends AutoCloseable> T own(T resource) {
    owned.add(Objects.requireNonNull(resource, "resource"));
    return resource;
  }

  /** Keeps a client open from before its initialization, so a failed one is closed too. */
  public <T extends AutoCloseable> T open(
      T client, OrdinaryDevPrivateListener.Initializer<? super T> initializer) throws IOException {
    own(client);
    initializer.init(client);
    return client;
  }

  public boolean running() {
    synchronized (lock) {
      return started
          && !closed
          && servers.stream().noneMatch(server -> server.isShutdown() || server.isTerminated());
    }
  }

  /** The bound ports, in the order the listeners were added. */
  public List<Integer> ports() {
    return servers.stream().map(Server::getPort).toList();
  }

  @Override
  public void close() throws IOException {
    synchronized (lock) {
      if (closed) return;
      closed = true;
      servers.reversed().forEach(Server::shutdownNow);
      IOException failure = null;
      try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (var server : servers) {
          server.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      for (var resource : owned.reversed()) {
        try {
          resource.close();
        } catch (Exception closing) {
          if (failure == null) failure = new IOException("First-walk listener close failed");
          failure.addSuppressed(closing);
        }
      }
      if (failure != null) throw failure;
    }
  }

  @FunctionalInterface
  public interface Composition {
    void compose(FirstWalkListeners listeners) throws IOException;
  }
}
