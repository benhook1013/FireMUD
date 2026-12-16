package net.firedevops.firemud.gamesession.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.grpc.BindableService;
import java.util.Map;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.AdminAuthorizationException;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadWorkloadGuard;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.ssl.SslBundles;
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
  void authenticReadinessRequiresFixtureOptInAndTheBoundMtlsListener() {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain("fixture.pem");
    tls.setPrivateKey("fixture.key");
    tls.setCaCert("fixture-ca.pem");
    var runner =
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CommonSecurityAutoConfiguration.class))
            .withUserConfiguration(RunOwnedFixtureTerminalProofConfiguration.class)
            .withBean("jwtUtil", JwtUtil.class, () -> mock(JwtUtil.class))
            .withBean(
                CanonicalInitialAdmissionRepository.class,
                () -> mock(CanonicalInitialAdmissionRepository.class))
            .withBean(ServiceEndpointsProperties.class, ServiceEndpointsProperties::new)
            .withBean(CommonGrpcClientProperties.class, () -> tls)
            .withBean(GrpcChannelFactory.class, GrpcChannelFactory::new)
            .withBean(SslBundles.class, () -> mock(SslBundles.class))
            .withPropertyValues(
                "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true",
                "firemud.canonical-game-instance-launch-association-owner-read.enabled=true",
                "firemud.grpc.workload-namespace=fixture",
                "FIREMUD_SMOKE_RUN_ID=test-fixture-run",
                "spring.grpc.server.ssl.enabled=true",
                "spring.grpc.server.ssl.bundle=firemud-grpc",
                "spring.grpc.server.ssl.client-auth=REQUIRE",
                "firemud.pre-v1.gate-waivers.enabled=true");
    runner.run(context -> {
      assertThat(context).hasBean("runOwnedFixtureTerminalProofReceiver");
      assertThat(context).doesNotHaveBean("runOwnedFixtureJwtReadinessReceiver");
    });
    var optedIn =
        runner.withPropertyValues("FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED=true");
    optedIn.run(context -> {
      assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
      assertThat(context).hasBean("runOwnedFixtureTerminalProofReceiver");
      var receiver = context.getBean("runOwnedFixtureJwtReadinessReceiver", BindableService.class);
      assertThat(receiver.bindService().getMethods())
          .extracting(method -> method.getMethodDescriptor().getFullMethodName())
          .containsExactly(GameSessionJwtReadinessProbeOwnerWorkloadGuard.METHOD_NAME);
    });
    optedIn
        .withPropertyValues("firemud.pre-v1.gate-waivers.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean("runOwnedFixtureJwtReadinessReceiver"));
    optedIn
        .withPropertyValues("spring.grpc.server.ssl.client-auth=NONE")
        .run(context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Fixture JWT readiness requires a run-owned mTLS listener"));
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
