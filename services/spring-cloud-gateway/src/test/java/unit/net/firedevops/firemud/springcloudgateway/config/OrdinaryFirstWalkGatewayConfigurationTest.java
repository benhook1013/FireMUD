package net.firedevops.firemud.springcloudgateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.Map;
import net.firedevops.firemud.springcloudgateway.websocket.AuthenticatedGameplayWebSocketClient;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class OrdinaryFirstWalkGatewayConfigurationTest {
  private static final String BRIDGE = "firemud.gateway.gameplay.bridge.";
  private static final String LISTENER = "firemud.gateway.tcp-proxy-listener.";

  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final TcpProxyTlsListener listener = mock(TcpProxyTlsListener.class);
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withUserConfiguration(
              ListenerSettings.class, OrdinaryFirstWalkGatewayConfiguration.class)
          .withBean(TcpProxyTlsListener.class, () -> listener)
          .withBean(
              AuthenticatedGameplayWebSocketClient.class,
              () -> mock(AuthenticatedGameplayWebSocketClient.class));

  @BeforeEach
  void install() throws Exception {
    when(listener.isRunning()).thenReturn(true);
    when(listener.isTlsMaterialHealthy()).thenReturn(true);
    install =
        FirstWalkTestInstall.create(directory, OrdinaryFirstWalkGatewayConfiguration.SERVICE)
            .set(
                BRIDGE + "authenticated-upstream-url",
                "wss://game-session-service.playable-dev.svc.cluster.local:8444/ws/game/tcp")
            .set(LISTENER + "enabled", "true")
            .set(LISTENER + "trust-profile", "production_uri")
            .set(
                LISTENER + "production-uri.uri-san",
                "spiffe://firemud/ns/playable-dev/sa/tcp-proxy-service");
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner);
  }

  @Test
  void startsWithTheExactPrivateLinks() {
    FirstWalkStartupContract.exactWhenOn(runner, install);
  }

  @Test
  void isDownWhileThePrivateListenerCannotServe() {
    when(listener.isTlsMaterialHealthy()).thenReturn(false);
    runner
        .withPropertyValues(install.properties())
        .run(context ->
            assertThat(
                    context
                        .getBean("firstWalkHealthIndicator", HealthIndicator.class)
                        .health()
                        .getStatus())
                .isEqualTo(Status.DOWN));
  }

  @Test
  void refusesEveryOtherEnvironment() {
    FirstWalkStartupContract.refusals(runner, install);
    FirstWalkStartupContract.refusesWithout(runner, install, "pod-ip");
  }

  @Test
  void refusesEveryOtherLink() {
    Map.of(
            "no Game Session address",
            BRIDGE + "authenticated-upstream-url=",
            "Game Session in another namespace",
            BRIDGE
                + "authenticated-upstream-url="
                + "wss://game-session-service.firemud.svc.cluster.local:8444/ws/game/tcp",
            "no private listener",
            LISTENER + "enabled=false",
            "no trust profile",
            LISTENER + "trust-profile=",
            "trust by network address",
            LISTENER + "trust-profile=development_cidr",
            "TCP Proxy of another namespace",
            LISTENER + "production-uri.uri-san=spiffe://firemud/ns/firemud/sa/tcp-proxy-service",
            "another workload",
            LISTENER
                + "production-uri.uri-san="
                + "spiffe://firemud/ns/playable-dev/sa/game-session-service",
            "the fixture readiness relay",
            BRIDGE + "installed-tcp-readiness-enabled=true")
        .forEach((name, change) ->
            FirstWalkStartupContract.refuses(runner, install, name, new String[] {change}));
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties
  @Import(GatewayTcpProxyListenerProperties.class)
  static class ListenerSettings {}
}
