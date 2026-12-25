package net.firedevops.firemud.gamesession.repository;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Default-off registration that lets PLAY use the ordinary first-walk owners. When selected,
 * startup fails unless the composed {@link OrdinaryFirstWalkAdmission} is supplied; there is no
 * fallback to an installed fixture. The {@code playable-dev} Pods run with the {@code prod}
 * profile; the composition itself exists only in that namespace with the first walk switched on.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!installed-play-kind")
@ConditionalOnProperty(
    name = {
      "firemud.game-session.authenticated-gameplay.enabled",
      "firemud.game-session.ordinary-first-walk-admission.enabled"
    },
    havingValue = "true")
class OrdinaryFirstWalkAdmissionConfiguration {
  @Bean
  OrdinaryGameplayAdmissionOwner ordinaryGameplayAdmissionOwner(
      OrdinaryFirstWalkAdmission composition) {
    return composition.admission();
  }
}
