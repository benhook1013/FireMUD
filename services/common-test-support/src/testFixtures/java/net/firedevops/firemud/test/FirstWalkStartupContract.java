package net.firedevops.firemud.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * What every service's first-walk startup must do: nothing by default, exact when on, or refuse.
 */
public final class FirstWalkStartupContract {
  private FirstWalkStartupContract() {}

  /** The shared beans every service supplies; TLS files come from the test properties. */
  public static ApplicationContextRunner runner() {
    var meters = new SimpleMeterRegistry();
    return new ApplicationContextRunner()
        .withUserConfiguration(WorkloadTls.class)
        .withBean(MeterRegistry.class, () -> meters)
        .withBean(
            LoggingInterceptor.class, () -> new LoggingInterceptor(mock(RuntimeIdentity.class)))
        .withBean(MetricsInterceptor.class, () -> new MetricsInterceptor(meters))
        .withBean(
            TracingInterceptor.class,
            () -> new TracingInterceptor(OpenTelemetry.noop().getTracer("test")));
  }

  public static void offByDefault(ApplicationContextRunner runner) {
    runner.run(context ->
        assertThat(context)
            .hasNotFailed()
            .doesNotHaveBean("firstWalkWorkload")
            .doesNotHaveBean("firstWalkListeners")
            .doesNotHaveBean("firstWalkHealthIndicator"));
  }

  /** Every named port is served while the context lives and is released when it closes. */
  public static void exactWhenOn(
      ApplicationContextRunner runner, FirstWalkTestInstall install, int... ports) {
    runner
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          for (var port : ports) {
            assertThat(listening(port)).as("port " + port).isTrue();
          }
          assertThat(
                  context
                      .getBean("firstWalkHealthIndicator", HealthIndicator.class)
                      .health()
                      .getStatus())
              .isEqualTo(Status.UP);
        });
    nothingListens(ports);
  }

  public static void refusals(
      ApplicationContextRunner runner, FirstWalkTestInstall install, int... ports) {
    FirstWalkTestInstall.refusals()
        .forEach((name, changes) ->
            refuses(runner, install, name, changes.toArray(String[]::new), ports));
  }

  /** A partial configuration must refuse: each setting is blanked in turn. */
  public static void refusesWithout(
      ApplicationContextRunner runner, FirstWalkTestInstall install, String... settings) {
    for (var setting : settings) {
      refuses(
          runner, install, "no " + setting, new String[] {"firemud.first-walk." + setting + "="});
    }
  }

  public static void refuses(
      ApplicationContextRunner runner,
      FirstWalkTestInstall install,
      String name,
      String[] changes,
      int... ports) {
    runner
        .withPropertyValues(install.properties())
        .withPropertyValues(changes)
        .run(context -> assertThat(context).as(name).hasFailed());
    nothingListens(ports);
  }

  private static void nothingListens(int... ports) {
    for (var port : ports) {
      assertThat(listening(port)).as("port " + port).isFalse();
    }
  }

  private static boolean listening(int port) {
    try (var socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
      return true;
    } catch (IOException refused) {
      return false;
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class WorkloadTls {
    @Bean
    CommonGrpcClientProperties workloadTls(Environment environment) {
      var tls = new CommonGrpcClientProperties();
      tls.setCertChain(environment.getProperty("firemud.grpc.cert-chain"));
      tls.setPrivateKey(environment.getProperty("firemud.grpc.private-key"));
      tls.setCaCert(environment.getProperty("firemud.grpc.ca-cert"));
      return tls;
    }
  }
}
