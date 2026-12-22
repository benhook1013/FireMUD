package net.firedevops.firemud.entitymanagement.config;

import io.grpc.BindableService;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Registers only the immutable preseeded actor reads for an opted-in run-owned fixture. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = {
      "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
      "FIREMUD_SMOKE_PRESEEDED_ACTOR_READS_ENABLED"
    },
    havingValue = "true")
class RunOwnedPreseededActorReadsConfiguration {
  @Bean
  BindableService runOwnedPreseededActorReads(
      CharacterRepository characters,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${spring.grpc.server.ssl.enabled:false}") boolean tls,
      @Value("${spring.grpc.server.ssl.client-auth:NONE}") String clientAuth) {
    if (runId.isBlank() || !tls || !"REQUIRE".equalsIgnoreCase(clientAuth)) {
      throw new IllegalStateException("Fixture preseeded actor reads require a run and mTLS");
    }
    var factory = new PreseededActorAssignmentConfiguration();
    return factory.bindRunOwnedPreseededActorReads(
        namespace, characters, factory.preseededActorAssignmentReceiptService(characters));
  }
}
