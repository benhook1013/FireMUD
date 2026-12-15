package unit.net.firedevops.firemud.gamedesign.config;

import static org.assertj.core.api.Assertions.assertThat;

import net.firedevops.firemud.common.account.StartSessionRedeemedOperationProjectionClient;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.gamedesign.config.PendingWorldLaunchReadConfiguration;
import net.firedevops.firemud.gamedesign.service.impl.PendingWorldLaunchReadAuthorizer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PendingWorldLaunchReadConfigurationTest {
  @Test
  void pendingOperationOwnerClientsAreNotComposedByDefault() {
    new ApplicationContextRunner()
        .withUserConfiguration(PendingWorldLaunchReadConfiguration.class)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(PendingWorldLaunchReadAuthorizer.class);
          assertThat(context).doesNotHaveBean(StartSessionRedeemedOperationProjectionClient.class);
          assertThat(context).doesNotHaveBean(CanonicalGameInstanceLaunchAssociationClient.class);
        });
  }
}
