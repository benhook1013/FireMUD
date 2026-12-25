package net.firedevops.firemud.worldmanagement.tenant;

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/**
 * Keeps Gateway's libraries out of the other services' automatic configuration. The first-walk
 * proof has them all on one classpath; their images do not.
 */
public final class GatewayClasspathFilter
    implements AutoConfigurationImportFilter, EnvironmentAware {
  private boolean gateway;

  @Override
  public void setEnvironment(Environment environment) {
    gateway =
        OrdinaryFirstWalkCluster.GATEWAY.equals(environment.getProperty("spring.application.name"));
  }

  @Override
  public boolean[] match(String[] candidates, AutoConfigurationMetadata metadata) {
    var matches = new boolean[candidates.length];
    for (int i = 0; i < candidates.length; i++) {
      matches[i] =
          gateway
              || candidates[i] == null
              || !candidates[i].startsWith("org.springframework.cloud.gateway.");
    }
    return matches;
  }
}
