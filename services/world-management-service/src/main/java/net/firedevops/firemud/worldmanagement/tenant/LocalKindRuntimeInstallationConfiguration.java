package net.firedevops.firemud.worldmanagement.tenant;

import java.nio.file.Path;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;

/** Connects World's run-owned fixture to the isolated Kind installation owner. */
@Configuration(proxyBeanMethods = false)
@Profile("run-owned-kind-world-installation & !prod")
@ConditionalOnProperty(
    name = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
    havingValue = "true")
class LocalKindRuntimeInstallationConfiguration {
  @Bean
  WorldRuntimeInstallationRegistry localKindRuntimeInstallationRegistry(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      @Value("${SERVICE_SCHEMA:public}") String schema,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${firemud.world.kind-installation.socket:}") String socket,
      @Value("${firemud.world.kind-installation.artifact-digest:}") String digest,
      @Value("${firemud.world.kind-installation.late-pin:false}") boolean latePin) {
    if (!"dev".equals(namespace)) {
      throw new IllegalArgumentException(
          "The isolated Kind installation requires the dev namespace");
    }
    if (latePin && !digest.isEmpty()) {
      throw new IllegalArgumentException("Use either the initial or the late artifact pin");
    }
    return new WorldRuntimeInstallationRegistry(
        dsl,
        transactions,
        schema,
        namespace,
        latePin
            ? LocalKindProtectedInstallationSource.withLatePin(Path.of(socket))
            : new LocalKindProtectedInstallationSource(Path.of(socket), digest));
  }
}
