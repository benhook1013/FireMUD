package net.firedevops.firemud.accountservice.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.BindableService;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureScope;
import net.firedevops.firemud.accountservice.service.session.AccountJwtSignerBootstrapCoordinator;
import net.firedevops.firemud.accountservice.service.session.AccountSignerReadinessScope;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Conditional registration only; protected mounts and owners are not created here. */
class AccountSignerLifecycleConfigurationTest {
  private static final String[] BOTH = {
    "firemud.account.jwt-signer.lifecycle.enabled=true",
    "firemud.account.jwt-signer.materialization.enabled=true"
  };

  @Test
  void ordinaryDeploymentRegistersTheWholeLifecycleWithoutAnyFixture() {
    lazy("prod")
        .withPropertyValues(BOTH)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(names(context, AccountSignerReadinessScope.class))
              .containsExactly("accountDeployedSignerReadinessScope");
          assertThat(names(context, AccountInstalledFixtureScope.class)).isEmpty();
          assertThat(names(context, AccountJwtSignerBootstrapCoordinator.class)).hasSize(1);
          assertThat(names(context, BindableService.class)).hasSize(3);
          assertThat(names(context, AccountSignerReadinessPeerInterceptor.class)).hasSize(1);
          assertThat(
                  context
                      .getBean(
                          "accountSignerMaterializerWorkloadMethods", WorkloadGrpcMethods.class)
                      .fullMethodNames())
              .hasSize(6)
              .allMatch(
                  name -> name.startsWith("account.v1.AccountJwtSignerMaterializationService/"));
          assertThat(
                  context
                      .getBean("accountSignerReadinessWorkloadMethods", WorkloadGrpcMethods.class)
                      .fullMethodNames())
              .hasSize(4)
              .allMatch(AccountSignerReadinessPeerInterceptor::protects);
        });
  }

  @ParameterizedTest
  @CsvSource({
    "prod, firemud.account.jwt-signer.lifecycle.enabled=false",
    "prod, firemud.account.jwt-signer.materialization.enabled=false",
    "dev, firemud.pre-v1.gate-waivers.enabled=true",
    "installed-play-kind, unrelated=true"
  })
  void staysUnregisteredUnlessBothSwitchesAreOnInAnOrdinaryDeployment(
      String profile, String override) {
    lazy(profile)
        .withPropertyValues(BOTH)
        .withPropertyValues(override)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(names(context, AccountSignerReadinessScope.class)).isEmpty();
          assertThat(names(context, AccountJwtSignerBootstrapCoordinator.class)).isEmpty();
        });
  }

  private static String[] names(
      org.springframework.context.ApplicationContext context, Class<?> type) {
    return context.getBeanNamesForType(type, true, false);
  }

  private static ApplicationContextRunner lazy(String profile) {
    return new ApplicationContextRunner()
        .withUserConfiguration(AccountSignerLifecycleConfiguration.class)
        .withInitializer(context -> {
          context.getEnvironment().setActiveProfiles(profile);
          context.addBeanFactoryPostProcessor(factory -> {
            for (String name : factory.getBeanDefinitionNames()) {
              factory.getBeanDefinition(name).setLazyInit(true);
            }
          });
        });
  }
}
