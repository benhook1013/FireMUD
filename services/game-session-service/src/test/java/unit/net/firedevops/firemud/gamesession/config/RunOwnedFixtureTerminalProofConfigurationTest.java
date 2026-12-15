package net.firedevops.firemud.gamesession.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.AdminAuthorizationException;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadWorkloadGuard;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

class RunOwnedFixtureTerminalProofConfigurationTest {
  @Test
  void omittedFixturePropertiesRegisterNoTerminalProofReceiver() {
    try (var context = new AnnotationConfigApplicationContext()) {
      context.register(RunOwnedFixtureTerminalProofConfiguration.class);
      context.refresh();
      assertThat(context.containsBean("runOwnedFixtureTerminalProofReceiver")).isFalse();
      assertThat(context.containsBean("runOwnedFixtureGrpcAuthentication")).isFalse();
    }
  }

  @Test
  void bothOptInsSelectOnlyTheFixtureRegistrationDefinitions() {
    try (var context = new AnnotationConfigApplicationContext()) {
      context.getEnvironment().getPropertySources().addFirst(
          new MapPropertySource("fixture-opt-ins", Map.of(
              "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", true,
              "firemud.canonical-game-instance-launch-association-owner-read.enabled", true)));
      context.register(RunOwnedFixtureTerminalProofConfiguration.class);
      context.addBeanFactoryPostProcessor(factory -> {
        for (String name : factory.getBeanDefinitionNames()) {
          if (name.startsWith("runOwnedFixture")) {
            factory.getBeanDefinition(name).setLazyInit(true);
          }
        }
      });
      context.refresh();
      assertThat(context.containsBeanDefinition("runOwnedFixtureTerminalProofReceiver")).isTrue();
      assertThat(context.containsBeanDefinition("runOwnedFixtureGrpcAuthentication")).isTrue();
    }
  }

  @Test
  void transportGuardKeepsItsSameNamespaceWorldPolicy() {
    var guard = new CanonicalInitialAdmissionOwnerReadWorkloadGuard("fixture");
    assertThatCode(() -> guard.requireWorldManagementTransportPeer(world("fixture")))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> guard.requireWorldManagementTransportPeer(world("other")))
        .isInstanceOf(AdminAuthorizationException.class);
    assertThatThrownBy(() -> guard.requireWorldManagementTransportPeer(null))
        .isInstanceOf(AdminAuthorizationException.class);
  }

  private static GrpcPeerIdentity world(String namespace) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/world-management-service",
        namespace,
        "world-management-service");
  }
}
