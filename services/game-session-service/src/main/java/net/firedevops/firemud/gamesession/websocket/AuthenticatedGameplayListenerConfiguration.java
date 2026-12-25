package net.firedevops.firemud.gamesession.websocket;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureFinalAdmission;
import org.apache.catalina.connector.Connector;
import org.apache.commons.logging.LogFactory;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.tomcat.SslConnectorCustomizer;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.Ssl;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.filter.OncePerRequestFilter;

/** Dedicated mTLS connector for authenticated gameplay custody. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "firemud.gameplay.authenticated-listener",
    name = "enabled",
    havingValue = "true")
public class AuthenticatedGameplayListenerConfiguration {
  private static final String TCP_READINESS = "/internal/gameplay/tcp/readiness";

  Filter authenticatedGameplayPathFilter(int port) {
    return authenticatedGameplayPathFilter(port, "", null, null);
  }

  @Bean
  Filter authenticatedGameplayPathFilter(
      @Value("${firemud.gameplay.authenticated-listener.port:8444}") int port,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      ObjectProvider<InstalledFixtureFinalAdmission> finalOwner,
      ObjectProvider<DirectTextWorldSelectionService> selections) {
    return new OncePerRequestFilter() {
      @Override
      protected void doFilterInternal(
          HttpServletRequest request, HttpServletResponse response, FilterChain chain)
          throws ServletException, IOException {
        if (TCP_READINESS.equals(request.getRequestURI())) {
          if (!"GET".equals(request.getMethod())
              || request.getQueryString() != null
              || !"dev".equals(namespace)
              || !AuthenticatedDirectTextIngress.isAuthenticatedGatewayRequest(
                  new ServletServerHttpRequest(request), port, namespace)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
          }
          var admission = finalOwner == null ? null : finalOwner.getIfAvailable();
          var menu = selections == null ? null : selections.getIfAvailable();
          response.setHeader("Cache-Control", "no-store");
          response.setStatus(
              admission != null && menu != null && admission.readyForFreshFixture(menu)
                  ? HttpServletResponse.SC_NO_CONTENT
                  : HttpServletResponse.SC_SERVICE_UNAVAILABLE);
          return;
        }
        if (request.getLocalPort() == port
            && !AuthenticatedDirectTextIngress.TCP_PATH.equals(request.getRequestURI())
            && !AuthenticatedDirectTextIngress.WEB_PATH.equals(request.getRequestURI())
            && !AuthenticatedDirectTextIngress.FIXTURE_WEBSOCKET_PATH.equals(
                request.getRequestURI())) {
          response.sendError(HttpServletResponse.SC_NOT_FOUND);
          return;
        }
        chain.doFilter(request, response);
      }
    };
  }

  @Bean
  WebServerFactoryCustomizer<TomcatServletWebServerFactory> authenticatedGameplayConnector(
      SslBundles bundles,
      @Value("${firemud.gameplay.authenticated-listener.port:8444}") int port,
      @Value("${server.port:8080}") int publicPort) {
    if (port <= 0 || port > 65535 || port == publicPort)
      throw new IllegalArgumentException("Distinct internal gameplay TLS port required");
    return factory -> {
      Connector connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
      connector.setPort(port);
      connector.setScheme("https");
      connector.setSecure(true);
      ((AbstractHttp11Protocol<?>) connector.getProtocolHandler()).setSSLEnabled(true);
      SslConnectorCustomizer tls =
          new SslConnectorCustomizer(
              LogFactory.getLog(AuthenticatedGameplayListenerConfiguration.class),
              connector,
              Ssl.ClientAuth.NEED);
      tls.customize(bundles.getBundle("firemud-grpc"), Map.of());
      bundles.addBundleUpdateHandler("firemud-grpc", bundle -> tls.update(null, bundle));
      factory.addAdditionalConnectors(connector);
    };
  }
}
