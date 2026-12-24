package net.firedevops.firemud.springcloudgateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.springcloudgateway.config.TcpProxyTlsListener;
import net.firedevops.firemud.springcloudgateway.websocket.AuthenticatedGameplayWebSocketClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.SslInfo;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
class InstalledTcpProxyGameplayReadinessFilterTest {
  @Mock private TcpProxyTrustPolicy trust;
  @Mock private ObjectProvider<AuthenticatedGameplayWebSocketClient> clients;
  @Mock private AuthenticatedGameplayWebSocketClient client;
  @Mock private TcpProxyTlsListener listener;

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void delayedUpstreamSuccessRequiresCurrentListenerTlsMaterial(boolean stillHealthy) {
    SslInfo peer = mock(SslInfo.class);
    var exchange = readinessExchange(peer);
    var filter = new InstalledTcpProxyGameplayReadinessFilter(trust, clients, listener);
    AtomicBoolean tlsHealthy = new AtomicBoolean(true);
    when(trust.isDedicatedListenerRequest(exchange)).thenReturn(true);
    when(trust.authenticatePeer(peer)).thenReturn(true);
    when(listener.isTlsMaterialHealthy()).thenAnswer(ignored -> tlsHealthy.get());
    when(clients.getIfAvailable()).thenReturn(client);
    Sinks.One<Boolean> upstream = Sinks.one();
    when(client.checkTcpReadiness()).thenReturn(upstream.asMono());

    // The listener admits this request while healthy. Complete the upstream
    // exchange only after the listener's credential reload health may change.
    assertThat(listener.isTlsMaterialHealthy()).isTrue();
    StepVerifier.create(
            filter.filter(exchange, ignored -> Mono.error(new AssertionError("unexpected route"))))
        .then(
            () -> {
              assertThat(upstream.currentSubscriberCount()).isOne();
              assertThat(exchange.getResponse().getStatusCode()).isNull();
              tlsHealthy.set(stillHealthy);
              assertThat(upstream.tryEmitValue(true)).isEqualTo(Sinks.EmitResult.OK);
            })
        .expectComplete()
        .verify(Duration.ofSeconds(5));

    assertThat(exchange.getResponse().getStatusCode())
        .isEqualTo(stillHealthy ? HttpStatus.NO_CONTENT : HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(exchange.getResponse().getHeaders().getCacheControl()).isEqualTo("no-store");
  }

  @Test
  void unauthenticatedPeerIsStillRefusedBeforeUpstreamRead() {
    SslInfo peer = mock(SslInfo.class);
    var exchange = readinessExchange(peer);
    var filter = new InstalledTcpProxyGameplayReadinessFilter(trust, clients, listener);
    when(trust.isDedicatedListenerRequest(exchange)).thenReturn(true);
    when(trust.authenticatePeer(peer)).thenReturn(false);

    filter
        .filter(exchange, ignored -> Mono.error(new AssertionError("unexpected route")))
        .block(Duration.ofSeconds(5));

    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    verifyNoInteractions(clients, client, listener);
  }

  private static MockServerWebExchange readinessExchange(SslInfo peer) {
    return MockServerWebExchange.from(
        MockServerHttpRequest.get(AuthenticatedGameplayWebSocketClient.TCP_READINESS_PATH)
            .sslInfo(peer)
            .build());
  }
}
