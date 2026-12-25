package net.firedevops.firemud.common.security;

import io.grpc.Server;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;

/**
 * One unstarted playable-dev listener and the outbound owner clients opened for it. The
 * installation decides when to start the listener; closing this closes everything it owns.
 */
public final class OrdinaryDevPrivateListener implements AutoCloseable {
  private final Server server;
  private final Clients clients;

  private OrdinaryDevPrivateListener(Server server, Clients clients) {
    this.server = Objects.requireNonNull(server);
    this.clients = clients;
  }

  /** Opens clients and builds the listener together; a failure closes whatever was opened. */
  public static OrdinaryDevPrivateListener open(Composition composition) throws IOException {
    var clients = new Clients();
    try {
      return new OrdinaryDevPrivateListener(composition.create(clients), clients);
    } catch (IOException | RuntimeException failure) {
      try {
        clients.close();
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  /** The same-namespace owner's service name, or a private port-forward to it. */
  public static void requireOwnerEndpoint(String service, String endpoint) {
    if (endpoint == null
        || !Pattern.matches(
            "(?:localhost|127\\.0\\.0\\.1|"
                + Pattern.quote(service)
                + "(?:\\.playable-dev(?:\\.svc(?:\\.cluster\\.local)?)?)?):[1-9][0-9]{0,4}",
            endpoint)
        || Integer.parseInt(endpoint.substring(endpoint.lastIndexOf(':') + 1)) > 65535) {
      throw new IllegalArgumentException("Explicit private " + service + " endpoint required");
    }
  }

  public Server server() {
    return server;
  }

  @Override
  public void close() throws IOException {
    server.shutdownNow();
    clients.close();
  }

  @FunctionalInterface
  public interface Composition {
    Server create(Clients clients) throws IOException;
  }

  @FunctionalInterface
  public interface Initializer<T> {
    void init(T client) throws IOException;
  }

  /** Initialized owner clients, closed in reverse order. */
  public static final class Clients {
    private final List<AutoCloseable> opened = new ArrayList<>();

    private Clients() {}

    public <T extends AbstractReloadingBlockingGrpcClient<?>> T open(
        T client, Initializer<? super T> initializer) throws IOException {
      own(client);
      initializer.init(client);
      return client;
    }

    public <T extends AutoCloseable> T own(T resource) {
      opened.add(Objects.requireNonNull(resource));
      return resource;
    }

    private void close() throws IOException {
      IOException failure = null;
      for (var resource : opened.reversed()) {
        try {
          resource.close();
        } catch (Exception closing) {
          if (failure == null) failure = new IOException("Private owner client close failed");
          failure.addSuppressed(closing);
        }
      }
      opened.clear();
      if (failure != null) throw failure;
    }
  }
}
