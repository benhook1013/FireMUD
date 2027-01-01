package net.firedevops.firemud.gamesession.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.firedevops.firemud.gamesession.command.text.ObservedDirectTextTransport;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import org.apache.catalina.servlets.DefaultServlet;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.websocket.server.WsContextListener;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.standard.StandardWebSocketHandlerAdapter;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/** Starts at the admission boundary. The listener and the socket being revoked are real. */
public final class RevocableGameSession implements AutoCloseable {
  private final Tomcat server = new Tomcat();
  private final AuthenticatedDirectTextSessions sessions;
  private final CompletableFuture<Consumer<AdmittedSessions.EndReason>> ended =
      new CompletableFuture<>();
  private final CountDownLatch enteredClose = new CountDownLatch(1);
  private final CountDownLatch releaseClose = new CountDownLatch(1);
  private final AtomicInteger opened = new AtomicInteger();
  private final AtomicReference<WebSocketSession> player = new AtomicReference<>();

  public RevocableGameSession() {
    var admissions = mock(AdmittedSessions.class);
    var registration = mock(AdmittedSessions.Session.class);
    when(admissions.serve(any(), any()))
        .thenAnswer(call -> {
          ended.complete(call.getArgument(1));
          return registration;
        });
    var beans = new StaticListableBeanFactory(Map.of("admissions", admissions));
    sessions =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
  }

  public URI start(Path directory) throws Exception {
    server.setBaseDir(directory.toString());
    server.setPort(0);
    server.getConnector().setProperty("address", "127.0.0.1");
    var context = server.addContext("", directory.toString());
    context.setParentClassLoader(getClass().getClassLoader());
    Tomcat.addServlet(context, "default", new DefaultServlet());
    context.addServletMappingDecoded("/", "default");
    context.addApplicationListener(WsContextListener.class.getName());
    server.start();
    var container =
        (ServerContainer) context.getServletContext().getAttribute(ServerContainer.class.getName());
    container.addEndpoint(
        ServerEndpointConfig.Builder.create(StandardWebSocketHandlerAdapter.class, "/game")
            .configurator(
                new ServerEndpointConfig.Configurator() {
                  @Override
                  public <T> T getEndpointInstance(Class<T> type) {
                    return type.cast(endpoint());
                  }
                })
            .build());
    return URI.create("ws://127.0.0.1:" + server.getConnector().getLocalPort() + "/game");
  }

  private StandardWebSocketHandlerAdapter endpoint() {
    var ingress = mock(AuthenticatedDirectTextIngress.class);
    when(ingress.transport())
        .thenReturn(
            new ObservedDirectTextTransport(
                Integer.toString(opened.incrementAndGet()), UUID.randomUUID()));
    var session =
        new StandardWebSocketSession(
            new HttpHeaders(),
            Map.of(AuthenticatedDirectTextIngress.ATTRIBUTE, ingress),
            null,
            null);
    return new StandardWebSocketHandlerAdapter(
        new TextWebSocketHandler() {
          @Override
          public void afterConnectionEstablished(WebSocketSession socket) {
            sessions.open(socket);
            player.set(socket);
            sessions.require(socket).serve(mock(OrdinaryGameplayAdmissionOwner.Admitted.class));
          }

          @Override
          public void afterConnectionClosed(WebSocketSession socket, CloseStatus status)
              throws Exception {
            sessions.close(socket, status);
            // Tomcat invokes this synchronously, before closing the underlying TCP connection.
            enteredClose.countDown();
            if (!releaseClose.await(15, TimeUnit.SECONDS))
              throw new IllegalStateException("Close stalled");
          }
        },
        session);
  }

  /** Sends ordinary game text to the one admitted player, as a command's answer would. */
  public void sendText(String text) throws Exception {
    ended.get(10, TimeUnit.SECONDS);
    Objects.requireNonNull(player.get()).sendMessage(new TextMessage(text));
  }

  public long revoke() throws Exception {
    var callback = ended.get(10, TimeUnit.SECONDS);
    long started = System.nanoTime();
    Thread.startVirtualThread(() -> callback.accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT));
    assertThat(enteredClose.await(4, TimeUnit.SECONDS)).isTrue();
    return started;
  }

  public void assertStillBlocked() {
    assertThat(opened.get()).isOne();
    assertThat(releaseClose.getCount()).isOne();
  }

  @Override
  public void close() throws Exception {
    releaseClose.countDown();
    try {
      sessions.closeAll();
      server.stop();
    } finally {
      server.destroy();
    }
  }
}
