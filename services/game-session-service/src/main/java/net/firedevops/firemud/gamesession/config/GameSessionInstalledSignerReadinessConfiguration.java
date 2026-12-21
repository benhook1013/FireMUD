package net.firedevops.firemud.gamesession.config;

import io.grpc.BindableService;
import java.nio.file.Path;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerRepository;
import net.firedevops.firemud.gamesession.service.GameSessionFixtureJwtReadinessReceiver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("installed-play-kind & !prod & !production")
@ConditionalOnProperty(
    name = {
      "FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED",
      "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED"
    },
    havingValue = "true")
@ConditionalOnProperty(
    prefix = "firemud.auth.grpc",
    name = "interceptor-enabled",
    havingValue = "true",
    matchIfMissing = true)
class GameSessionInstalledSignerReadinessConfiguration {
  @Bean
  GameSessionInstalledSignerReadiness gameSessionInstalledSignerReadiness(
      GameplayAdmissionPointerRepository pointers,
      CommonGrpcClientProperties grpcClient,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${spring.grpc.server.port:6565}") int port,
      @Value("${spring.grpc.server.ssl.enabled:false}") boolean tls,
      @Value("${spring.grpc.server.ssl.bundle:}") String bundle,
      @Value("${spring.grpc.server.ssl.client-auth:NONE}") String clientAuth,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH:}") String capability,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_SHA256:}") String capabilityDigest,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${FIREMUD_SMOKE_COMPOSE_PROJECT_NAME:}") String project,
      @Value("${FIREMUD_SMOKE_ACCOUNT_READINESS_LEAF_SPKI_SHA256:}") String accountSpki) {
    if (!RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE.equals(namespace)
        || port != GameSessionInstalledSignerReadiness.PORT
        || !tls
        || !"firemud-grpc".equals(bundle)
        || !"REQUIRE".equalsIgnoreCase(clientAuth)
        || grpcClient.isPlaintext()
        || grpcClient.getCaCert() == null) {
      throw new IllegalStateException("Installed signer readiness requires the dev mTLS listener");
    }
    return new GameSessionInstalledSignerReadiness(
        pointers,
        Path.of(capability),
        capabilityDigest,
        runId,
        project,
        accountSpki,
        Path.of(grpcClient.getCaCert()));
  }

  @Bean
  BindableService gameSessionInstalledSignerReadinessReceiver(
      GameSessionInstalledSignerReadiness fixture,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      SslBundles sslBundles) {
    return GameSessionFixtureJwtReadinessReceiver.explicitRegistration(
        RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE,
        endpoints,
        tls,
        channels,
        sslBundles,
        fixture::requireCurrentClosedFixture);
  }
}
