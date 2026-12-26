package net.firedevops.firemud.common.firstwalk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Server;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

class FirstWalkWorkloadTest {
  private static final String WORLD = "world-management-service";
  @TempDir Path temporary;
  private FirstWalkTestInstall install;

  @BeforeEach
  void mount() throws Exception {
    install = FirstWalkTestInstall.create(temporary, WORLD);
  }

  @Test
  void exactSettingsGiveTheMountedTargetAndAddresses() {
    var workload = require(WORLD);
    assertThat(workload.address(FirstWalkPorts.WORLD_LAUNCH)).isEqualTo("127.0.0.1:17611");
    assertThat(FirstWalkWorkload.endpoint(WORLD, FirstWalkPorts.WORLD_LAUNCH))
        .isEqualTo("world-management-service.playable-dev.svc.cluster.local:17611");
    assertThat(workload.target().worldSlug()).isEqualTo("small-world");
    assertThat(workload.target().gameDesignVersionRowId()).isEqualTo(7);
    assertThat(workload.operatorTrust().getTrustManagers()).hasSize(1);
    assertThat(workload.podUid().toString()).startsWith("33333333");
  }

  @Test
  void refusesEveryPartialOrForeignSetting() {
    FirstWalkTestInstall.refusals()
        .forEach((name, change) -> {
          var environment = environment();
          for (var property : change) {
            var pair = property.split("=", 2);
            if (pair[0].equals("spring.profiles.active")) environment.setActiveProfiles(pair[1]);
            else environment.setProperty(pair[0], pair[1]);
          }
          assertThatThrownBy(() -> require(environment, WORLD))
              .as(name)
              .isInstanceOf(RuntimeException.class);
        });
    var disabled = environment();
    disabled.setProperty(FirstWalkWorkload.ENABLED, "false");
    assertThatThrownBy(() -> require(disabled, WORLD)).hasMessageContaining("not enabled");
    assertThatThrownBy(() -> require("account-service")).hasMessageContaining("do not match");
  }

  @Test
  void refusesAnotherTarget() throws Exception {
    var original = Files.readString(install.root().resolve("target/target.json"));
    for (var change :
        Map.of(
                "\"gameDesignVersionRowId\":7", "\"gameDesignVersionRowId\":0",
                "small-world", "Small World",
                "\"namespace\":\"playable-dev\"", "\"namespace\":\"firemud\"",
                "\"generation\":\"test-1\"", "\"generation\":\"test-2\"",
                "\"realmSlug\":\"small-realm\",", "",
                "{\"schema\"", "{\"extra\":1,\"schema\"",
                "\"tenantId\"", "\"tenantId\":\"\",\"tenantId\"")
            .entrySet()) {
      install.target(original.replace(change.getKey(), change.getValue()));
      assertThatThrownBy(() -> require(WORLD).target())
          .as(change.getValue())
          .isInstanceOf(IllegalStateException.class);
    }
    install.target(original + " {}");
    assertThatThrownBy(() -> require(WORLD).target()).isInstanceOf(IllegalStateException.class);
    install.target(original + " ".repeat(17_000));
    assertThatThrownBy(() -> require(WORLD).target()).hasMessageContaining("too large");
    install.target(original);
    install.write("target/target.json", original + " ");
    assertThatThrownBy(() -> require(WORLD).target()).hasMessageContaining("digest");
  }

  @Test
  void followsKubernetesLinksButNeverOutOfTheMount() throws Exception {
    var target = install.root().resolve("target");
    var data = Files.createDirectory(target.resolve("..2026"));
    Files.move(target.resolve("target.json"), data.resolve("target.json"));
    Files.createSymbolicLink(target.resolve("..data"), Path.of("..2026"));
    Files.createSymbolicLink(target.resolve("target.json"), Path.of("..data/target.json"));
    assertThat(require(WORLD).target().realmSlug()).isEqualTo("small-realm");

    var outside = temporary.resolve("outside.json");
    Files.move(data.resolve("target.json"), outside);
    Files.createSymbolicLink(data.resolve("target.json"), outside);
    assertThatThrownBy(() -> require(WORLD).target()).hasMessageContaining("outside its mount");
  }

  @Test
  void refusesTheWorkloadCaAsOperatorCa() throws Exception {
    install.write("operator/ca.crt", Files.readString(Path.of(install.tls().getCaCert())));
    assertThatThrownBy(() -> require(WORLD).operatorTrust()).hasMessageContaining("workload CA");
  }

  @Test
  void bindsTheDocumentedEnvironmentNames() {
    var environment = environment();
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of("FIREMUD_FIRST_WALK_POD_IP", "10.1.2.3")));
    ConfigurationPropertySources.attach(environment);
    assertThat(require(environment, WORLD).address(1)).isEqualTo("10.1.2.3:1");
  }

  @Test
  void aFailedStartClosesEverythingInReverse() {
    var closed = new ArrayList<String>();
    assertThatThrownBy(() ->
            FirstWalkListeners.start(listeners -> {
              listeners.own(() -> closed.add("first"));
              listeners.own(() -> closed.add("second"));
              listeners.add(mock(Server.class));
              throw new IOException("bind");
            }))
        .hasMessage("bind");
    assertThat(closed).containsExactly("second", "first");
  }

  @Test
  void allStuckServersTogetherHoldUpAShutdownForAtMostFiveSeconds() throws Exception {
    var waits = new ArrayList<Long>();
    var closed = new ArrayList<String>();
    var stuck = mock(Server.class);
    when(stuck.awaitTermination(anyLong(), any()))
        .thenAnswer(call -> {
          waits.add(call.<TimeUnit>getArgument(1).toMillis(call.<Long>getArgument(0)));
          Thread.sleep(50);
          return false;
        });
    var listeners =
        FirstWalkListeners.compose(composed -> {
          composed.own(() -> closed.add("client"));
          composed.add(stuck);
          composed.add(stuck);
        });
    listeners.close();
    assertThat(waits).hasSize(2);
    assertThat(waits.getFirst()).isBetween(1L, 5_000L);
    assertThat(waits.getLast()).isLessThanOrEqualTo(waits.getFirst() - 50);
    assertThat(closed).containsExactly("client");
  }

  @Test
  void aPortThatCannotBeBoundStopsTheListenersAlreadyServing() throws Exception {
    var closed = new ArrayList<String>();
    var serving = mock(Server.class);
    var occupied = mock(Server.class);
    when(occupied.start()).thenThrow(new IOException("port in use"));
    assertThatThrownBy(() ->
            FirstWalkListeners.start(listeners -> {
              listeners.own(() -> closed.add("first"));
              listeners.own(() -> closed.add("second"));
              listeners.add(serving);
              listeners.add(occupied);
            }))
        .hasMessage("port in use");
    verify(serving).start();
    verify(serving).shutdownNow();
    verify(occupied).shutdownNow();
    assertThat(closed).containsExactly("second", "first");
  }

  private MockEnvironment environment() {
    var environment = new MockEnvironment();
    for (var property : install.properties()) {
      var pair = property.split("=", 2);
      environment.setProperty(pair[0], pair[1]);
    }
    return environment;
  }

  private FirstWalkWorkload require(String service) {
    return require(environment(), service);
  }

  private FirstWalkWorkload require(MockEnvironment environment, String service) {
    var tls = install.tls();
    tls.setCertChain(environment.getProperty("firemud.grpc.cert-chain"));
    return FirstWalkWorkload.require(
        environment,
        service,
        tls,
        mock(LoggingInterceptor.class),
        mock(MetricsInterceptor.class),
        mock(TracingInterceptor.class));
  }
}
