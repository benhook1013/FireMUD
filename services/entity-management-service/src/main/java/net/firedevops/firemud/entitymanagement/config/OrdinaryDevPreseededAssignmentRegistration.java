package net.firedevops.firemud.entitymanagement.config;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.entitymanagement.client.AccountPreseededActorStagingEligibilityClient;
import net.firedevops.firemud.entitymanagement.client.AccountRuntimeIdentityClient;
import net.firedevops.firemud.entitymanagement.client.GameSessionCanonicalGameplayRosterOwnerReadClient;
import net.firedevops.firemud.entitymanagement.client.GameSessionPreseededActorAssignmentOwnerReadClient;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.service.OrdinaryDevPreseededActorAssignmentOwner;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.service.impl.CanonicalGameplayRosterGrpcAdapter;
import net.firedevops.firemud.entitymanagement.service.impl.OrdinaryDevPreseededActorAssignmentIngress;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterServiceGrpc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Entity's private {@code playable-dev} listener for the assigned first character. It is not a
 * Spring bean; an installation composes it, starts it and owns every supplied client.
 */
public final class OrdinaryDevPreseededAssignmentRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevPreseededAssignmentRegistration() {}

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      GrpcDevOperatorCustodyClient custody,
      AccountRuntimeIdentityClient accountIdentity,
      AccountPreseededActorStagingEligibilityClient stagingEligibility,
      GameSessionPreseededActorAssignmentOwnerReadClient assignmentSource,
      GameSessionCanonicalGameplayRosterOwnerReadClient rosterSource,
      CharacterRepository characters,
      PlatformTransactionManager transactions,
      MeterRegistry meters,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    Objects.requireNonNull(transactions, "transactions");
    var ports = new PreseededActorAssignmentConfiguration();
    var owner =
        new OrdinaryDevPreseededActorAssignmentOwner(
            enabled,
            namespace,
            OrdinaryDevPreseededActorAssignmentOwner.Custody.account(custody),
            ports.enabledPreseededActorAccountIdentityPort(
                Objects.requireNonNull(accountIdentity, "accountIdentity")),
            ports.enabledPreseededActorStagingEligibilityPort(
                Objects.requireNonNull(stagingEligibility, "stagingEligibility")),
            ports.preseededActorAssignmentOwnerEvidencePort(
                Objects.requireNonNull(assignmentSource, "assignmentSource"), NAMESPACE),
            characters,
            new TransactionTemplate(transactions));
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        NAMESPACE,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.ENTITY_PRESEEDED_ASSIGNMENT,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.of(
            new OrdinaryDevPreseededActorAssignmentIngress(owner).bindService(),
            actorReads(
                characters,
                PreseededActorAssignmentReceiptService.ordinaryDev(characters, transactions)),
            rosterReads(characters, rosterSource, meters)));
  }

  /** World's receipt read and Game Session's runtime reference; never the canonical write. */
  static ServerServiceDefinition actorReads(
      CharacterRepository characters, PreseededActorAssignmentReceiptService receipts) {
    return new PreseededActorAssignmentConfiguration()
        .bindRunOwnedPreseededActorReads(NAMESPACE, characters, receipts)
        .bindService();
  }

  /** Game Session's two assigned-character roster reads; no player-created roster. */
  static ServerServiceDefinition rosterReads(
      CharacterRepository characters,
      GameSessionCanonicalGameplayRosterOwnerReadClient rosterSource,
      MeterRegistry meters) {
    var configuration = new CanonicalGameplayRosterConfiguration();
    var source =
        configuration.gameSessionCanonicalGameplayRosterOwnerEvidencePort(
            Objects.requireNonNull(rosterSource, "rosterSource"), NAMESPACE);
    var handler =
        new CanonicalGameplayRosterGrpcAdapter(
            configuration.canonicalGameplayRosterService(source, characters),
            configuration.canonicalGameplayRosterSelectedAssignmentService(source, characters),
            Objects.requireNonNull(meters, "meters"));
    return ServerInterceptors.intercept(
        ServerServiceDefinition.builder(CanonicalGameplayRosterServiceGrpc.SERVICE_NAME)
            .addMethod(
                CanonicalGameplayRosterServiceGrpc.getListPreseededRosterMethod(),
                ServerCalls.asyncUnaryCall(handler::listPreseededRoster))
            .addMethod(
                CanonicalGameplayRosterServiceGrpc.getReadSelectedPreseededAssignmentMethod(),
                ServerCalls.asyncUnaryCall(handler::readSelectedPreseededAssignment))
            .build(),
        configuration.canonicalGameplayRosterPeerInterceptor(NAMESPACE));
  }
}
