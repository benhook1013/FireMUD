package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lettuce.core.RedisURI;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class InstalledPlayCoordinationTlsPolicyTest {
  private static final RedisURI URI = RedisURI.create("rediss://redis-coord:6379");

  @Test
  void missingInstalledPairNeverFallsBackToOrdinaryTrust() {
    var environment = new MockEnvironment().withProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE", "dev");
    environment.setActiveProfiles("installed-play-kind", "local-fixture");

    assertThatThrownBy(() -> InstalledPlayCoordinationTls.options(URI, environment, "", ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Installed PLAY Coordination CA trust is invalid");
  }

  @Test
  void ordinaryClientWithoutInstalledInputsKeepsItsExistingTrustPath() {
    var environment = new MockEnvironment();
    environment.setActiveProfiles("dev");

    assertThat(InstalledPlayCoordinationTls.options(URI, environment, "", "")).isEmpty();
  }
}
