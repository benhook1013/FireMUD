package net.firedevops.firemud.tcpproxy.stub;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.test.ReactiveTestApplicationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.publisher.Flux;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

class GatewayStubApplicationCloseRelayTest {

  private static final Duration WAIT = Duration.ofSeconds(10);

  @Test
  void relaysQueuedMessagesBeforeClientClose() throws Exception {
    List<String> targetEvents = new CopyOnWriteArrayList<>();
    CountDownLatch targetClosed = new CountDownLatch(1);
    DisposableServer target =
        HttpServer.create()
            .port(0)
            .route(routes ->
                routes.ws(
                    "/ws/game",
                    (in, out) -> {
                      in.receiveCloseStatus()
                          .subscribe(status -> {
                            targetEvents.add("CLOSE " + status.code());
                            targetClosed.countDown();
                          });
                      return in.receive().asString().doOnNext(targetEvents::add).then();
                    }))
            .bindNow();
    ReactiveTestApplicationSupport.ReactiveAppHolder gateway = null;
    try {
      gateway =
          ReactiveTestApplicationSupport.startReactiveApp(
              Map.of(
                  "gateway.stub.target-uri",
                  "ws://localhost:" + target.port() + "/ws/game",
                  "management.endpoint.health.group.liveness.include",
                  "livenessState",
                  "management.endpoint.health.group.readiness.include",
                  "readinessState,gameplayRouteReadiness"),
              GatewayStubApplication.class);

      new ReactorNettyWebSocketClient()
          .execute(
              URI.create(gateway.websocketUrl()),
              session ->
                  session
                      .send(Flux.just("first", "second").map(session::textMessage))
                      .then(session.close(CloseStatus.NORMAL)))
          .block(WAIT);

      assertThat(targetClosed.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
      assertThat(targetEvents).containsExactly("first", "second", "CLOSE 1000");
    } finally {
      if (gateway != null) {
        gateway.close();
      }
      target.disposeNow();
    }
  }
}
