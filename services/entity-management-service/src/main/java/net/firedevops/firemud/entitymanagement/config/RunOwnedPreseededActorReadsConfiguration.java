package net.firedevops.firemud.entitymanagement.config;

import io.grpc.BindableService;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.v1.CanonicalPreseededActorAssignmentServiceGrpc;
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
    var receiptOwner = factory.preseededActorAssignmentReceiptService(characters);
    var disabledAssignment =
        factory.preseededActorAssignmentService(
            factory.disabledRunOwnedPreseededAssignmentAuthority(),
            factory.disabledPreseededActorAccountIdentityPort(),
            factory.disabledPreseededActorStagingEligibilityPort(),
            factory.unavailablePreseededActorAssignmentOwnerEvidencePort(),
            characters);
    var handler =
        factory.canonicalPreseededActorAssignmentGrpcService(
            namespace, disabledAssignment, receiptOwner);
    var reads =
        ServerServiceDefinition.builder(CanonicalPreseededActorAssignmentServiceGrpc.SERVICE_NAME)
            .addMethod(
                CanonicalPreseededActorAssignmentServiceGrpc
                    .getReadPreseededActorAssignmentReceiptMethod(),
                ServerCalls.asyncUnaryCall(handler::readPreseededActorAssignmentReceipt))
            .addMethod(
                CanonicalPreseededActorAssignmentServiceGrpc
                    .getReadPreseededActorRuntimeReferenceMethod(),
                ServerCalls.asyncUnaryCall(handler::readPreseededActorRuntimeReference))
            .build();
    var peerGuard = factory.canonicalPreseededActorAssignmentPeerInterceptor(namespace);
    return () -> ServerInterceptors.intercept(reads, peerGuard);
  }
}
