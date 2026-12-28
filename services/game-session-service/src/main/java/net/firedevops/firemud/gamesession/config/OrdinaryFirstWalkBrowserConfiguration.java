package net.firedevops.firemud.gamesession.config;

import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.security.GatewayConnectContextKeys;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewayVerificationKeySource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

/**
 * Trusts Gateway's browser connections by its one mounted public key. Default off, and only inside
 * the {@code playable-dev} first walk.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = {FirstWalkWorkload.ENABLED, "firemud.first-walk.browser.enabled"},
    havingValue = "true")
class OrdinaryFirstWalkBrowserConfiguration {
  private static final int MAX_KEY_BYTES = 4 * 1024;

  /** Primary over the always-present source that knows no key. */
  @Bean
  @Primary
  GatewayVerificationKeySource firstWalkGatewayContextKey(
      FirstWalkWorkload workload, Environment environment) {
    if (!environment.getProperty(
        "firemud.gameplay.authenticated-listener.enabled", Boolean.class, false)) {
      throw FirstWalkWorkload.refused(
          "browser connections need firemud.gameplay.authenticated-listener.enabled=true");
    }
    return GatewayConnectContextKeys.verificationKey(
        workload.file("connect-context-verification", "public.pem", MAX_KEY_BYTES));
  }
}
