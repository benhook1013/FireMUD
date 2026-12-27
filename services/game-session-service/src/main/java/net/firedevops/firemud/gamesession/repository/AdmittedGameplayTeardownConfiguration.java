package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.RedisClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Default-off registration of the one owner that ends ordinary admissions and settles lost FINALs,
 * with its durable sweep. When selected, startup fails unless its sources are supplied.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = {
      "firemud.game-session.authenticated-gameplay.enabled",
      "firemud.game-session.admitted-teardown.enabled"
    },
    havingValue = "true")
class AdmittedGameplayTeardownConfiguration {
  private static final Duration ACCOUNT_LIMIT = Duration.ofSeconds(10);

  /** The same owners that ordinary admission writes through, supplied by its composition. */
  record Sources(
      DSLContext dsl,
      RedisClient coordination,
      RedisScriptCatalog scripts,
      CanonicalGameplayTenantGameplayTagRepository tags,
      CanonicalGameplayIssuerBootstrapPartitionRedisOwner.CurrentIssuerStateSource issuerSource,
      AccountTenantCapacityClient account,
      ConnectedAdmissions connected,
      Clock clock) {}

  @Bean
  CanonicalGameplayAdmittedTeardownOwner admittedGameplayTeardown(Sources sources) {
    return new CanonicalGameplayAdmittedTeardownOwner(
        sources.dsl(),
        sources.coordination(),
        sources.scripts(),
        sources.tags(),
        sources.issuerSource(),
        receipt ->
            sources
                .account()
                .retireFinalized(
                    receipt,
                    OperationDeadline.start(
                        sources.clock(), sources.clock().millis() + ACCOUNT_LIMIT.toMillis())),
        sources.connected(),
        sources.clock());
  }

  @Bean
  Sweep admittedGameplayTeardownSweep(CanonicalGameplayAdmittedTeardownOwner owner) {
    return new Sweep(owner);
  }

  /** Runs beside the shared scheduler, so a slow owner never delays the game tick. */
  static final class Sweep {
    private static final Logger LOG = LoggerFactory.getLogger(Sweep.class);
    private final CanonicalGameplayAdmittedTeardownOwner owner;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean delivering = new AtomicBoolean();

    Sweep(CanonicalGameplayAdmittedTeardownOwner owner) {
      this.owner = Objects.requireNonNull(owner);
    }

    @Scheduled(fixedDelayString = "${firemud.game-session.admitted-teardown.sweep-ms:15000}")
    void start() {
      if (running.compareAndSet(false, true)) {
        Thread.ofVirtual().name("admitted-teardown-sweep").start(this::run);
      }
      if (delivering.compareAndSet(false, true)) {
        Thread.ofVirtual().name("admitted-receipt-sweep").start(this::deliver);
      }
    }

    private void deliver() {
      try {
        int remaining = owner.resumeReceiptDelivery();
        if (remaining > 0) LOG.info("Admitted receipt sweep left work remaining={}", remaining);
      } catch (RuntimeException unavailable) {
        LOG.warn("Admitted receipt sweep is unavailable and will be repeated", unavailable);
      } finally {
        delivering.set(false);
      }
    }

    private void run() {
      try {
        int deferred = owner.resumeUnfinished();
        if (deferred > 0) LOG.info("Admitted teardown sweep deferred attempts={}", deferred);
      } catch (RuntimeException unavailable) {
        LOG.warn("Admitted teardown sweep is unavailable and will be repeated", unavailable);
      } finally {
        running.set(false);
      }
    }
  }
}
