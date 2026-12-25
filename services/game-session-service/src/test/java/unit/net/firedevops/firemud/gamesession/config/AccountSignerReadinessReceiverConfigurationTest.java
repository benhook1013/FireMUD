package unit.net.firedevops.firemud.gamesession.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.grpc.BindableService;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import net.firedevops.firemud.gamesession.config.AccountSignerReadinessReceiverConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class AccountSignerReadinessReceiverConfigurationTest {
  private static final String ENABLED =
      "firemud.game-session.account-signer-readiness.enabled=true";
  private static final String[] MTLS = {
    "firemud.grpc.workload-namespace=games",
    "spring.grpc.server.ssl.enabled=true",
    "spring.grpc.server.ssl.bundle=firemud-grpc",
    "spring.grpc.server.ssl.client-auth=REQUIRE"
  };

  @Test
  void isAbsentByDefaultAndInTheInstalledFixture() {
    runner().withPropertyValues(MTLS).run(this::requireAbsent);
    runner()
        .withPropertyValues(MTLS)
        .withPropertyValues(ENABLED)
        .withInitializer(
            context -> context.getEnvironment().setActiveProfiles("installed-play-kind"))
        .run(this::requireAbsent);
  }

  @Test
  void enabledReceiverIsTokenlessOnlyForItsOwnMethodAndNeedsTheMtlsListener() {
    runner()
        .withPropertyValues(MTLS)
        .withPropertyValues(ENABLED)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(BindableService.class);
          assertThat(context.getBean(WorkloadGrpcMethods.class).fullMethodNames())
              .containsExactly(
                  "game_session.v1.GameSessionJwtReadinessReceiverService/ReceiveReadinessProbe");
        });
    runner()
        .withPropertyValues(MTLS)
        .withPropertyValues(ENABLED, "spring.grpc.server.ssl.client-auth=OPTIONAL")
        .run(context -> assertThat(context).hasFailed());
  }

  private void requireAbsent(
      org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
    assertThat(context).hasNotFailed();
    assertThat(context).doesNotHaveBean(BindableService.class);
    assertThat(context).doesNotHaveBean(WorkloadGrpcMethods.class);
  }

  private static ApplicationContextRunner runner() {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain("client.crt");
    tls.setPrivateKey("client.key");
    tls.setCaCert("ca.crt");
    return new ApplicationContextRunner()
        .withUserConfiguration(AccountSignerReadinessReceiverConfiguration.class)
        .withBean(ServiceEndpointsProperties.class, ServiceEndpointsProperties::new)
        .withBean(CommonGrpcClientProperties.class, () -> tls)
        .withBean(GrpcChannelFactory.class, () -> mock(GrpcChannelFactory.class))
        .withBean(SslBundles.class, () -> mock(SslBundles.class));
  }
}
