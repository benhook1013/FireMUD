package net.firedevops.firemud.accountservice.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AccountInstalledFixtureSignerWiringTest {
  @Test
  void rendererAccountProfilePassesReceiverAndInventoryEligibilityWithoutUsingKeys() {
    var environment =
        new MockEnvironment()
            .withProperty("spring.application.name", "account-service")
            .withProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE", "dev")
            .withProperty("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", "true")
            .withProperty(AccountInstalledFixtureReadiness.ENABLED, "true")
            .withProperty(PreV1GateWaivers.PROPERTY, "false")
            .withProperty("firemud.account.jwt-signer.materialization.enabled", "true")
            .withProperty("FIREMUD_JWT_VERIFIER_CONFIG", "{}");
    environment.setActiveProfiles("local-fixture", "installed-play-kind");

    assertThatCode(() -> new AccountInstalledFixtureReadinessConfiguration(environment))
        .doesNotThrowAnyException();
    assertThat(AccountJwtSignerLifecycleComponents.installedSignerInventory(environment)).isTrue();
  }

  @Test
  void ordinaryAccountInventoryDoesNotRequireInstalledFixtureEligibility() {
    var environment =
        new MockEnvironment().withProperty("spring.application.name", "account-service");

    assertThat(AccountJwtSignerLifecycleComponents.installedSignerInventory(environment)).isFalse();
  }
}
