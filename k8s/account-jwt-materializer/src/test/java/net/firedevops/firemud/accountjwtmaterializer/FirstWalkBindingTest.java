package net.firedevops.firemud.accountjwtmaterializer;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The binding that the first-walk install tool writes; test-first-walk-install.py keeps it current.
 */
class FirstWalkBindingTest {
  @Test
  void theInstallToolsBindingIsAccepted() throws Exception {
    try (var input = FirstWalkBindingTest.class.getResourceAsStream("/first-walk-binding.json")) {
      var binding = ProtectedBinding.parse(input.readAllBytes());
      assertThat(binding.namespace()).isEqualTo("playable-dev");
      assertThat(binding.accountTarget())
          .isEqualTo("account-service.playable-dev.svc.cluster.local:6565");
    }
  }
}
