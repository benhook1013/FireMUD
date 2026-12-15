package net.firedevops.firemud.gamesession.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.Map;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.AdminAuthorizationException;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadWorkloadGuard;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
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
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "fixture-opt-ins",
                  Map.of(
                      "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", true,
                      "firemud.canonical-game-instance-launch-association-owner-read.enabled",
                          true)));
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
  void fixtureUsesExactlyOneJwtInterceptorWithoutChangingTheDefaultComposition() {
    var runner =
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CommonSecurityAutoConfiguration.class))
            .withUserConfiguration(RunOwnedFixtureTerminalProofConfiguration.class)
            .withBean("jwtUtil", JwtUtil.class, () -> mock(JwtUtil.class))
            .withBean(
                CanonicalInitialAdmissionRepository.class,
                () -> mock(CanonicalInitialAdmissionRepository.class));
    runner.run(context -> {
      assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
      assertThat(context).doesNotHaveBean("runOwnedFixtureTerminalProofReceiver");
      assertThat(context.getBean(AuthTokenInterceptor.class))
          .isExactlyInstanceOf(AuthTokenInterceptor.class);
    });
    runner
        .withPropertyValues(
            "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true",
            "firemud.canonical-game-instance-launch-association-owner-read.enabled=true",
            "firemud.grpc.workload-namespace=fixture")
        .run(context -> {
          assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
          assertThat(context).hasBean("runOwnedFixtureTerminalProofReceiver");
          assertThat(context.getBean(AuthTokenInterceptor.class))
              .isInstanceOf(
                  RunOwnedFixtureTerminalProofConfiguration.FixtureTerminalProofInterceptor.class);
        });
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
