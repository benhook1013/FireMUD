package net.firedevops.firemud.gamesession.repository;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.OffsetDateTime;
import java.util.UUID;
import net.firedevops.firemud.common.persistence.LoginAttemptCleanup;
import org.jooq.DSLContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Calls the Flyway-owned PostgreSQL SKIP LOCKED sweep in one auto-committed statement. */
@Configuration(proxyBeanMethods = false)
@Profile("!(installed-play-kind & installed-play-first-open-only & !prod & !production)")
public class GameSessionLoginCleanupConfiguration {
  @Bean
  public LoginAttemptCleanup finishedLoginCleanup(DSLContext dsl, MeterRegistry registry) {
    return new LoginAttemptCleanup(
        registry,
        "game.session",
        (afterTime, afterRequest) -> {
          var page =
              dsl.fetchSingle(
                  "SELECT * FROM gs_sweep_finished_logins(?::timestamptz, ?::uuid)",
                  afterTime,
                  afterRequest);
          return new LoginAttemptCleanup.Page(
              page.get("deleted_count", Long.class),
              page.get("oldest_seconds", Long.class),
              page.get("next_time", OffsetDateTime.class),
              page.get("next_request", UUID.class));
        });
  }
}
