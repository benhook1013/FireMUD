package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.grpc.BindableService;
import java.nio.file.Path;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.worldmanagement.v1.WorldRuntimeFamilyCatalogReadServiceGrpc;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

class LocalKindRuntimeInstallationConfigurationTest {
  private static final String PROFILE = "run-owned-kind-world-installation";
  private static final String FIXTURE = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true";
  @TempDir Path fixtureDirectory;

  private String socket() {
    return fixtureDirectory
        .resolve("world-installation.sock")
        .toAbsolutePath()
        .normalize()
        .toString()
        .replace(java.io.File.separatorChar, '/');
  }

  private String socketInJson() {
    return socketInJson(socket());
  }

  private static String socketInJson(String socket) {
    return JsonMapper.builder().build().writeValueAsString(socket);
  }

  @Test
  void socketJsonRoundTripsSpecialCharacters() {
    String socket = "/synthetic/with space/quote\"/slash\\segment";
    String json = "{\"socket\":@SOCKET@}".replace("@SOCKET@", socketInJson(socket));
    assertThat(JsonMapper.builder().build().readTree(json).path("socket").stringValue())
        .isEqualTo(socket);
  }

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(LocalKindRuntimeInstallationConfiguration.class)
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

  @Test
  void requiresBothFixtureOptInsAndStaysDisabledInProduction() {
    contextRunner
        .withPropertyValues(FIXTURE)
        .run(
            context -> assertThat(context).doesNotHaveBean(WorldRuntimeInstallationRegistry.class));
    contextRunner
        .withPropertyValues("spring.profiles.active=" + PROFILE)
        .run(
            context -> assertThat(context).doesNotHaveBean(WorldRuntimeInstallationRegistry.class));
    contextRunner
        .withPropertyValues(FIXTURE, "spring.profiles.active=prod," + PROFILE)
        .run(
            context -> assertThat(context).doesNotHaveBean(WorldRuntimeInstallationRegistry.class));
  }

  @Test
  void composesOneRegistryForAnExplicitSocketAndExactDigest() {
    enabledInDev()
        .withPropertyValues(
            "firemud.world.kind-installation.socket=" + socket(),
            "firemud.world.kind-installation.artifact-digest=sha256:" + "f".repeat(64))
        .run(context -> assertThat(context).hasSingleBean(WorldRuntimeInstallationRegistry.class));
  }

  @Test
  void refusesAnIncompleteOrNonDevInstallation() {
    enabledInDev()
        .withPropertyValues("firemud.world.kind-installation.socket=" + socket())
        .run(context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseMessage("An exact SHA-256 artifact pin is required"));
    contextRunner
        .withPropertyValues(
            FIXTURE, "spring.profiles.active=" + PROFILE, "firemud.grpc.workload-namespace=preview")
        .run(context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseMessage("The isolated Kind installation requires the dev namespace"));
  }

  @Test
  void startsTheWorldConsumerWithTheRenderedInstallationProfileBeforeThePinExists() {
    var application =
        new SpringApplication(
            OwnerDependencies.class, LocalKindRuntimeInstallationConfiguration.class);
    application.setWebApplicationType(WebApplicationType.NONE);
    application.setBannerMode(Banner.Mode.OFF);
    try (var context =
        application.run(
            "--spring.config.location=optional:classpath:/empty-kind-world-test.yml",
            "--spring.profiles.active=test",
            "--" + FIXTURE,
            "--firemud.grpc.workload-namespace=dev",
            """
            --SPRING_APPLICATION_JSON={
              "spring":{"profiles":{"include":"run-owned-kind-world-installation"}},
              "firemud":{"world":{"kind-installation":{
                "socket":@SOCKET@,"late-pin":true
              }}}
            }
            """
                .replace("@SOCKET@", socketInJson())
                .strip())) {
      assertThat(context.getEnvironment().getActiveProfiles()).contains(PROFILE);
      assertThat(context.getBeansOfType(WorldRuntimeInstallationRegistry.class)).hasSize(1);
    }
  }

  @Test
  void startsBothWorldConsumersWithCombinedRenderedProfilesBeforeThePinExists()
      throws ClassNotFoundException {
    var application =
        new SpringApplication(
            OwnerDependencies.class,
            LocalKindRuntimeInstallationConfiguration.class,
            Class.forName(
                "net.firedevops.firemud.worldmanagement.config.RunOwnedWorldCatalogConfiguration"));
    application.setWebApplicationType(WebApplicationType.NONE);
    application.setBannerMode(Banner.Mode.OFF);
    try (var context =
        application.run(
            "--spring.config.location=optional:classpath:/empty-kind-world-test.yml",
            "--spring.profiles.active=test",
            "--" + FIXTURE,
            """
            --SPRING_APPLICATION_JSON={
              "spring":{"profiles":{"include":[
                "run-owned-kind-runtime-catalog","run-owned-kind-world-installation"]}},
              "firemud":{
                "auth":{"grpc":{"interceptor-enabled":true}},
                "grpc":{"workload-namespace":"dev"},
                "smoke":{"kind-runtime-catalog":{"enabled":true}},
                "world":{"kind-installation":{
                  "socket":@SOCKET@,"late-pin":true
                }}
              }
            }
            """
                .replace("@SOCKET@", socketInJson())
                .strip())) {
      assertThat(context.getEnvironment().getActiveProfiles())
          .contains(PROFILE, "run-owned-kind-runtime-catalog");
      assertThat(context.getBeansOfType(WorldRuntimeInstallationRegistry.class)).hasSize(1);
      assertThat(context.getBeansOfType(BindableService.class).values())
          .singleElement()
          .satisfies(receiver ->
              assertThat(receiver.bindService().getServiceDescriptor().getName())
                  .isEqualTo(WorldRuntimeFamilyCatalogReadServiceGrpc.SERVICE_NAME));
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class OwnerDependencies {
    @Bean
    DSLContext dslContext() {
      return mock(DSLContext.class);
    }

    @Bean
    JwtUtil jwtUtil() {
      return mock(JwtUtil.class);
    }

    @Bean
    GrpcAuthProperties grpcAuthProperties() {
      return new GrpcAuthProperties();
    }

    @Bean
    PlatformTransactionManager platformTransactionManager() {
      return mock(PlatformTransactionManager.class);
    }
  }

  private ApplicationContextRunner enabledInDev() {
    return contextRunner.withPropertyValues(
        FIXTURE, "spring.profiles.active=" + PROFILE, "firemud.grpc.workload-namespace=dev");
  }
}
