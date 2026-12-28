package net.firedevops.firemud.worldmanagement.tenant;

import static net.firedevops.firemud.worldmanagement.tenant.OrdinaryFirstWalkCluster.GATEWAY;
import static net.firedevops.firemud.worldmanagement.tenant.OrdinaryFirstWalkCluster.PKI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.tcpproxy.health.GatewayGameplayReadinessProbe;
import net.firedevops.firemud.tcpproxy.service.TcpProxyEventService;
import net.firedevops.firemud.tcpproxy.telnet.GatewayWebSocketClient;
import net.firedevops.firemud.tcpproxy.telnet.TelnetServer;
import net.firedevops.firemud.tcpproxy.testsupport.GameplayTelnetDriver;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * After both restarts Ash returns over a TCP socket. Use the proxy's actual line handler, readiness
 * poll and private TLS route to Gateway. Only the separate connection event sink is a stand-in.
 */
final class OrdinaryFirstWalkTelnet {
  private OrdinaryFirstWalkTelnet() {}

  static void returnThroughProxy(
      Path directory, String email, String password, String world, OrdinaryFirstWalkPlayer bryn)
      throws Exception {
    var tls =
        PKI.clientProperties(
            Files.createDirectories(directory.resolve("telnet")),
            PKI.identity("tcp-proxy-service"));
    try (var proxy = new AnnotationConfigApplicationContext()) {
      var environment = proxy.getEnvironment();
      environment.setActiveProfiles("test");
      proxy.registerBean(SimpleMeterRegistry.class, () -> new SimpleMeterRegistry());
      proxy.registerBean(
          GatewayWebSocketClient.class,
          () ->
              new GatewayWebSocketClient(
                  "wss://" + FirstWalkClusterNames.host(GATEWAY) + ":8443/ws/game",
                  tls.getCertChain(),
                  tls.getPrivateKey(),
                  tls.getCaCert(),
                  "",
                  false,
                  "",
                  false,
                  "true",
                  environment,
                  proxy.getBean(SimpleMeterRegistry.class)));
      proxy.register(GatewayGameplayReadinessProbe.class);
      proxy.refresh();
      var ready = proxy.getBean(GatewayGameplayReadinessProbe.class);
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (!ready.isReady()) {
        assertThat(System.nanoTime()).as("Gateway readiness for Telnet").isLessThan(end);
        TimeUnit.MILLISECONDS.sleep(100);
      }
      var listener =
          new TelnetServer(
              0,
              false,
              "",
              "",
              false,
              1,
              1,
              4096,
              proxy.getBean(SimpleMeterRegistry.class),
              mock(TcpProxyEventService.class),
              ready,
              proxy.getBean(GatewayWebSocketClient.class));
      listener.start();
      try (var ash =
          GameplayTelnetDriver.connect("localhost", listener.getPort(), Duration.ofSeconds(15))) {
        joinAndPlay(ash, email, password, world, bryn);
      } finally {
        listener.stop();
      }
    }
  }

  private static void joinAndPlay(
      GameplayTelnetDriver ash,
      String email,
      String password,
      String world,
      OrdinaryFirstWalkPlayer bryn)
      throws Exception {
    ash.awaitInitialGuidance();
    ash.sendLine("LOGIN " + email + " " + password);
    ash.readLineContaining("OK LOGIN");
    ash.sendLine("WORLDS");
    ash.readLineContaining(world);
    ash.sendLine("REALMS " + world);
    ash.readLineContaining("OK REALMS");
    ash.sendLine("JOIN " + world);
    ash.readLineContaining("OK JOIN");
    ash.sendLine("PLAY " + world);
    ash.readLineContaining("OK PLAY");
    int from = ash.responses().size();
    ash.sendLine("LOOK");
    ash.readLineContaining("a wool cloak");
    ash.sendLine("SAY quince");
    ash.readLineContaining("You say, \"Quince.\"");
    bryn.reads("Ash says, \"Quince.\"");
    bryn.type("SAY bramble");
    bryn.reads("You say, \"Bramble.\"");
    ash.readLineContaining("Bryn says, \"Bramble.\"");
    ash.sendLine("GET CLOAK");
    ash.readLineContaining("You pick up a wool cloak.");
    bryn.reads("Ash picks up a wool cloak.");
    ash.sendLine("WEAR CLOAK");
    ash.readLineContaining("You put on a wool cloak.");
    bryn.reads("Ash puts on a wool cloak.");
    ash.sendLine("INVENTORY");
    ash.readLineContaining("You are wearing a wool cloak.");
    ash.sendLine("REMOVE CLOAK");
    ash.readLineContaining("You take off a wool cloak.");
    bryn.reads("Ash takes off a wool cloak.");
    ash.sendLine("DROP CLOAK");
    ash.readLineContaining("You drop a wool cloak.");
    bryn.reads("Ash drops a wool cloak.");
    ash.sendLine("MOVE EAST");
    ash.readLineContaining("You move east.");
    ash.readLineContaining("Room: Selected destination");
    bryn.reads("Ash leaves east.");
    var lines = ash.responses();
    Files.write(
        Files.createDirectories(Path.of("build/reports/launched-things-walk"))
            .resolve("Ash over TCP.txt"),
        lines.subList(from, lines.size()));
  }
}
