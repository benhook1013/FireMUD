package net.firedevops.firemud.springcloudgateway.filter;

import net.firedevops.firemud.springcloudgateway.websocket.AuthenticatedGameplayWebSocketClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** Relays Game Session's readiness decision on the authenticated TCP Proxy listener. */
@Component
@ConditionalOnProperty(
    name = "firemud.gateway.gameplay.bridge.installed-tcp-readiness-enabled",
    havingValue = "true")
public final class InstalledTcpProxyGameplayReadinessFilter implements WebFilter {
  private final TcpProxyTrustPolicy trust;
  private final ObjectProvider<AuthenticatedGameplayWebSocketClient> clients;

  public InstalledTcpProxyGameplayReadinessFilter(
      TcpProxyTrustPolicy trust, ObjectProvider<AuthenticatedGameplayWebSocketClient> clients) {
    this.trust = trust;
    this.clients = clients;
  }

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    var request = exchange.getRequest();
    if (!AuthenticatedGameplayWebSocketClient.TCP_READINESS_PATH.equals(
        request.getURI().getRawPath())) {
      return chain.filter(exchange);
    }
    if (!HttpMethod.GET.equals(request.getMethod())
        || request.getURI().getRawQuery() != null
        || !trust.isDedicatedListenerRequest(exchange)
        || !trust.authenticatePeer(request.getSslInfo())) {
      exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
      return exchange.getResponse().setComplete();
    }

    var client = clients.getIfAvailable();
    Mono<Boolean> ready = client == null ? Mono.just(false) : client.checkTcpReadiness();
    return ready.flatMap(result -> {
      exchange.getResponse().getHeaders().setCacheControl("no-store");
      exchange
          .getResponse()
          .setStatusCode(
              result && trust.authenticatePeer(request.getSslInfo())
                  ? HttpStatus.NO_CONTENT
                  : HttpStatus.SERVICE_UNAVAILABLE);
      return exchange.getResponse().setComplete();
    });
  }
}
