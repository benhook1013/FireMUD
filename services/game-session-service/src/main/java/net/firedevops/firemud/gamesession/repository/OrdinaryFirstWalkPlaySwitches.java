package net.firedevops.firemud.gamesession.repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.gamesession.config.GameSessionAccountPublicJwksConfiguration;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.convert.ConversionException;
import org.springframework.core.env.Environment;

/**
 * Refuses a half-configured PLAY in an ordinary {@code playable-dev} first walk before any bean is
 * made. Launching alone needs none of these; LOGIN and PLAY need all of them.
 */
final class OrdinaryFirstWalkPlaySwitches implements BeanFactoryPostProcessor {
  static final String BINDING_ID = FirstWalkWorkload.PREFIX + ".coordination-binding-id";
  static final String LOGIN = "firemud.game-session.authenticated-gameplay.enabled";
  static final String ADMISSION = "firemud.game-session.ordinary-first-walk-admission.enabled";
  static final String TEARDOWN = "firemud.game-session.admitted-teardown.enabled";
  static final String CACHE_AGE =
      "firemud.game-session.account-public-jwks.maximum-cache-age-millis";
  private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
  static final List<String> SWITCHES =
      List.of(
          ADMISSION,
          LOGIN,
          TEARDOWN,
          "firemud.game-session.account-public-jwks.enabled",
          "firemud.canonical-gameplay-roster-owner-read.enabled",
          "firemud.canonical-game-instance-launch-association-owner-read.enabled");
  // Each would supply a second owner of LOGIN's Coordination or waive a check first walk keeps.
  private static final List<String> OTHER_OWNERS =
      List.of(
          "firemud.game-session.initial-gameplay-login.protected-sources.enabled",
          PreV1GateWaivers.PROPERTY);

  private final Environment environment;

  OrdinaryFirstWalkPlaySwitches(Environment environment) {
    this.environment = Objects.requireNonNull(environment);
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    if (!on(ADMISSION) && !on(LOGIN) && !on(TEARDOWN)) return;
    var wrong = new ArrayList<String>();
    SWITCHES.stream().filter(key -> !on(key)).map(key -> key + "=true").forEach(wrong::add);
    if (!DIGEST.matcher(environment.getProperty(BINDING_ID, "")).matches()) {
      wrong.add(BINDING_ID + "=<the Coordination storage digest>");
    }
    try {
      GameSessionAccountPublicJwksConfiguration.requiredMaximumAge(
          environment.getProperty(CACHE_AGE, Long.class, 0L));
    } catch (IllegalArgumentException | ConversionException unusable) {
      wrong.add(CACHE_AGE + "=<2000 to 300000>");
    }
    var name = "firemud.services.account-service";
    var endpoint = FirstWalkWorkload.endpoint("account-service", 6565);
    if (!endpoint.equals(environment.getProperty(name))) wrong.add(name + "=" + endpoint);
    OTHER_OWNERS.stream().filter(this::on).map(key -> key + "=false").forEach(wrong::add);
    if (!wrong.isEmpty()) {
      throw FirstWalkWorkload.refused(
          "letting players in needs all its settings together; set " + String.join(", ", wrong));
    }
  }

  private boolean on(String name) {
    return environment.getProperty(name, Boolean.class, false);
  }
}
