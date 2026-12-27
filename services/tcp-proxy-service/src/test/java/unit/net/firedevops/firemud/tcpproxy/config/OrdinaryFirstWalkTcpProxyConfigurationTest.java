package net.firedevops.firemud.tcpproxy.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.List;
import net.firedevops.firemud.tcpproxy.health.TcpProxyTrafficReadinessHealthIndicator;
import net.firedevops.firemud.tcpproxy.telnet.GatewayWebSocketClient;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

class OrdinaryFirstWalkTcpProxyConfigurationTest {
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final TcpProxyTrafficReadinessHealthIndicator traffic =
      mock(TcpProxyTrafficReadinessHealthIndicator.class);
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withUserConfiguration(OrdinaryFirstWalkTcpProxyConfiguration.class)
          .withBean(TcpProxyTrafficReadinessHealthIndicator.class, () -> traffic);

  @BeforeEach
  void install() throws Exception {
    when(traffic.health()).thenReturn(Health.up().build());
    install =
        FirstWalkTestInstall.create(directory, OrdinaryFirstWalkTcpProxyConfiguration.SERVICE)
            .set(
                "GATEWAY_WS_URL",
                "wss://spring-cloud-gateway-mtls.playable-dev.svc.cluster.local/ws/game");
  }

  @ParameterizedTest
  @ValueSource(strings = {"on", "yes", "1", "TRUE", " false "})
  void gatewayClientRejectsNonliteralFirstWalkEnabled(String value) {
    assertThatThrownBy(() ->
            new GatewayWebSocketClient(
                "ws://localhost/ws/game",
                "",
                "",
                "",
                "",
                false,
                "",
                false,
                value,
                new MockEnvironment(),
                new SimpleMeterRegistry()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("firemud.first-walk.enabled must be true or false");
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner);
  }

  @Test
  void startsWithTheExactGatewayLink() {
    FirstWalkStartupContract.exactWhenOn(runner, install);
  }

  @Test
  void isNotReadyWhileTelnetOrTheGatewayIsNot() {
    when(traffic.health()).thenReturn(Health.outOfService().build());
    runner
        .withPropertyValues(install.properties())
        .run(context ->
            assertThat(
                    context
                        .getBean("firstWalkHealthIndicator", HealthIndicator.class)
                        .health()
                        .getStatus())
                .isEqualTo(Status.OUT_OF_SERVICE));
  }

  @Test
  void refusesEveryOtherEnvironment() {
    FirstWalkStartupContract.refusals(runner, install);
    FirstWalkStartupContract.refusesWithout(runner, install, "pod-ip");
  }

  @Test
  void refusesEveryOtherLinkAndAnyFixedWorld() {
    for (var change :
        List.of(
            "GATEWAY_WS_URL=",
            "GATEWAY_WS_URL=ws://spring-cloud-gateway:8080/ws/game",
            "GATEWAY_WS_URL=wss://spring-cloud-gateway-mtls.firemud.svc.cluster.local/ws/game",
            "TCP_PROXY_DEFAULT_GAME_INSTANCE_ID=1",
            "TCP_PROXY_DEFAULT_TENANT_ID=1",
            "TCP_PROXY_DEFAULT_WORLD_SLUG=demo",
            "TCP_PROXY_DEFAULT_REALM_SLUG=production",
            "TCP_PROXY_DEFAULT_POINTER_VERSION=1",
            "firemud.tcp-proxy.protected-gameplay-readiness=true")) {
      FirstWalkStartupContract.refuses(runner, install, change, new String[] {change});
    }
  }
}
