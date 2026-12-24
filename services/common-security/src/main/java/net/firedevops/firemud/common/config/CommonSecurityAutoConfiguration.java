package net.firedevops.firemud.common.config;

import io.grpc.stub.AbstractStub;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.LoggingUtil;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GameplaySessionAttestationService;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.GrpcClientAuth;
import net.firedevops.firemud.common.security.HttpAuthProperties;
import net.firedevops.firemud.common.security.JwtAuthProperties;
import net.firedevops.firemud.common.security.JwtSecretWatcher;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.security.ReloadableJwtUtil;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;

@AutoConfiguration
public class CommonSecurityAutoConfiguration {
  private static final Logger logger = LoggingUtil.getLogger(CommonSecurityAutoConfiguration.class);
  private static final SecureRandom PROCESS_KEY_RANDOM = new SecureRandom();
  private static final String FIRST_OPEN_ONLY = "installed-play-first-open-only";
  private static final Set<String> INSTALLED_SIGNER_PROFILES =
      Set.of(
          "installed-play-kind",
          "dev",
          "local-fixture",
          "run-owned-kind-runtime-catalog",
          FIRST_OPEN_ONLY);

  @Bean
  @ConditionalOnMissingBean(JwtAuthProperties.class)
  @ConfigurationProperties(prefix = "firemud.auth")
  JwtAuthProperties jwtAuthProperties() {
    return new JwtAuthProperties();
  }

  @Bean
  @ConditionalOnMissingBean(GrpcAuthProperties.class)
  @ConfigurationProperties(prefix = "firemud.auth.grpc")
  GrpcAuthProperties grpcAuthProperties() {
    return new GrpcAuthProperties();
  }

  @Bean
  @ConditionalOnMissingBean(HttpAuthProperties.class)
  @ConfigurationProperties(prefix = "firemud.auth.http")
  HttpAuthProperties httpAuthProperties() {
    return new HttpAuthProperties();
  }

  @Bean(name = "jwtUtil")
  @ConditionalOnMissingBean(name = "jwtUtil")
  JwtUtil jwtUtil(JwtAuthProperties props, Environment environment) throws IOException {
    String secret = initialSecret(props, environment);
    ReloadableJwtUtil util = new ReloadableJwtUtil(secret, props.getJwtExpirationMs());
    String path = props.getJwtSecretPath();
    if (path != null && !path.isBlank()) {
      Path p = Path.of(path);
      util.updateSecret(Files.readString(p).trim());
    }
    return util;
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnBean(name = "jwtUtil")
  @ConditionalOnProperty(prefix = "firemud.auth", name = "jwt-secret-path")
  @ConditionalOnMissingBean(JwtSecretWatcher.class)
  JwtSecretWatcher jwtSecretWatcher(@Qualifier("jwtUtil") JwtUtil jwtUtil, JwtAuthProperties props)
      throws IOException {
    if (!(jwtUtil instanceof ReloadableJwtUtil reloadableJwtUtil)) {
      throw new IllegalStateException("firemud.auth.jwt-secret-path requires ReloadableJwtUtil");
    }
    Path path = Path.of(props.getJwtSecretPath());
    Runnable reload =
        () -> {
          try {
            reloadableJwtUtil.updateSecret(Files.readString(path).trim());
          } catch (IOException e) {
            logger.error("Failed to reload JWT secret", e);
          }
        };
    reload.run();
    return JwtSecretWatcher.createAndStart(path, reload);
  }

  @Bean
  @ConditionalOnBean(name = "jwtUtil")
  @ConditionalOnMissingBean(BlockingGrpcStubCustomizer.class)
  BlockingGrpcStubCustomizer blockingGrpcStubCustomizer(
      @Qualifier("jwtUtil") JwtUtil jwtUtil,
      GrpcAuthProperties grpcAuthProperties,
      ObjectProvider<RuntimeIdentity> runtimeIdentityProvider) {
    return new BlockingGrpcStubCustomizer() {
      @Override
      public <T extends AbstractStub<T>> T customize(T stub) {
        return grpcAuthProperties.isForceInternalServiceOutbound()
            ? GrpcClientAuth.attachInternal(stub, jwtUtil, runtimeIdentityProvider.getIfAvailable())
            : GrpcClientAuth.attach(stub, jwtUtil, runtimeIdentityProvider.getIfAvailable());
      }
    };
  }

  @Bean
  @ConditionalOnBean(name = "jwtUtil")
  @ConditionalOnMissingBean(GameplaySessionAttestationService.class)
  GameplaySessionAttestationService gameplaySessionAttestationService(
      @Qualifier("jwtUtil") JwtUtil jwtUtil) {
    return new GameplaySessionAttestationService(jwtUtil);
  }

  @Bean
  @GlobalServerInterceptor
  @ConditionalOnBean(name = "jwtUtil")
  @ConditionalOnProperty(
      prefix = "firemud.auth.grpc",
      name = "interceptor-enabled",
      havingValue = "true",
      matchIfMissing = true)
  @ConditionalOnMissingBean(AuthTokenInterceptor.class)
  AuthTokenInterceptor authTokenInterceptor(
      @Qualifier("jwtUtil") JwtUtil jwtUtil,
      GrpcAuthProperties props,
      ObjectProvider<WorkloadGrpcMethods> workloadMethods) {
    return new AuthTokenInterceptor(jwtUtil, WorkloadGrpcMethods.tokenless(props, workloadMethods));
  }

  private String initialSecret(JwtAuthProperties props, Environment environment) {
    String secret = props.getJwtSecret();
    String secretPath = props.getJwtSecretPath();
    if (installedSignerFixture(environment)) {
      if ((secret != null && !secret.isBlank()) || (secretPath != null && !secretPath.isBlank())) {
        throw new IllegalStateException(
            "Installed signer fixture does not accept a shared JWT secret");
      }
      // Legacy beans still start in these Pods. Their process-local key cannot authenticate
      // another Pod or satisfy an Account signer readiness receipt.
      return processLocalKey();
    }
    if (environment.getProperty("firemud.auth.jwt-process-local", Boolean.class, false)) {
      if ((secret != null && !secret.isBlank()) || (secretPath != null && !secretPath.isBlank())) {
        throw new IllegalStateException(
            "firemud.auth.jwt-process-local does not accept a shared JWT secret");
      }
      return processLocalKey();
    }
    if (secret != null && !secret.isBlank()) {
      return secret;
    }
    if (secretPath != null && !secretPath.isBlank()) {
      try {
        return Files.readString(Path.of(secretPath)).trim();
      } catch (IOException ex) {
        throw new IllegalStateException(
            "firemud.auth.jwt-secret-path could not be read: " + secretPath, ex);
      }
    }
    boolean testProfileActive =
        Arrays.stream(environment.getActiveProfiles())
            .map(String::toLowerCase)
            .anyMatch(profile -> profile.equals("test"));
    if (!testProfileActive) {
      throw new IllegalStateException(
          "firemud.auth.jwt-secret or firemud.auth.jwt-secret-path must be set");
    }
    String generated =
        UUID.randomUUID().toString().replace("-", "")
            + UUID.randomUUID().toString().replace("-", "");
    logger.info("Generated random JWT secret for test profile");
    props.setJwtSecret(generated);
    return generated;
  }

  private static String processLocalKey() {
    byte[] key = new byte[48];
    PROCESS_KEY_RANDOM.nextBytes(key);
    return Base64.getEncoder().encodeToString(key);
  }

  /** The installed Account receiver must use the same eligibility as isolated key selection. */
  public static void requireInstalledAccountSignerFixture(Environment environment) {
    if (!"account-service".equals(environment.getProperty("spring.application.name", ""))
        || !installedSignerFixture(environment)) {
      throw new IllegalStateException(
          "Installed Account signer fixture environment is unavailable");
    }
  }

  private static boolean installedSignerFixture(Environment environment) {
    Set<String> profiles = Set.copyOf(Arrays.asList(environment.getActiveProfiles()));
    String app = environment.getProperty("spring.application.name", "");
    return profiles.contains("installed-play-kind")
        && INSTALLED_SIGNER_PROFILES.containsAll(profiles)
        && ("account-service".equals(app) || "game-session-service".equals(app))
        && (!profiles.contains(FIRST_OPEN_ONLY) || "game-session-service".equals(app))
        && "dev".equals(environment.getProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE"))
        && environment.getProperty(
            "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", Boolean.class, false)
        && environment.getProperty(
            "FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED", Boolean.class, false)
        && !environment.getProperty("FIREMUD_JWT_VERIFIER_CONFIG", "").isBlank();
  }
}
