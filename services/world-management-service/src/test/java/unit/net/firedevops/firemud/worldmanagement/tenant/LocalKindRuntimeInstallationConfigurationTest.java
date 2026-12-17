package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

class LocalKindRuntimeInstallationConfigurationTest {
  private static final String PROFILE = "run-owned-kind-world-installation";
  private static final String FIXTURE = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true";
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
            "firemud.world.kind-installation.socket=/run/installation/owner.sock",
            "firemud.world.kind-installation.artifact-digest=sha256:" + "f".repeat(64))
        .run(context -> assertThat(context).hasSingleBean(WorldRuntimeInstallationRegistry.class));
  }

  @Test
  void refusesAnIncompleteOrNonDevInstallation() {
    enabledInDev()
        .withPropertyValues("firemud.world.kind-installation.socket=/run/installation/owner.sock")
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
                "socket":"/run/firemud-world-installation/world-installation.sock","late-pin":true
              }}}
            }
            """
                .strip())) {
      assertThat(context.getEnvironment().getActiveProfiles()).contains(PROFILE);
      assertThat(context.getBeansOfType(WorldRuntimeInstallationRegistry.class)).hasSize(1);
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class OwnerDependencies {
    @Bean
    DSLContext dslContext() {
      return mock(DSLContext.class);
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
