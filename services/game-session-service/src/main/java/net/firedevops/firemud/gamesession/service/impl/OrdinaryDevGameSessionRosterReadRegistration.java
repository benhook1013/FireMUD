package net.firedevops.firemud.gamesession.service.impl;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRosterRecoveryClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRosterReferenceRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterReferenceOwner;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterReferencePolicy;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayRosterOwnerReadServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Game Session's private listener for the reads Entity makes back while it assigns or lists the
 * assigned character. Roster retirement is not registered.
 */
public final class OrdinaryDevGameSessionRosterReadRegistration {
  private OrdinaryDevGameSessionRosterReadRegistration() {}

  /**
   * Composes the roster reference owner that both the admission path and this listener must share.
   * The installation supplies its configured retention policy; there is no default here.
   */
  public static CanonicalGameplayRosterReferenceOwner createReferenceOwner(
      boolean enabled,
      String namespace,
      DSLContext dsl,
      TransactionOperations transactions,
      CanonicalGameplayRosterReferencePolicy policy,
      CanonicalPublishedPlayerRouteReadService published,
      CanonicalPlayerRouteReadService routes,
      CanonicalInitialAdmissionRepository admissions,
      CanonicalGameplayRosterRecoveryClient recovery,
      MeterRegistry meters) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) {
      throw new IllegalArgumentException("Explicit playable-dev roster reference owner required");
    }
    return new CanonicalGameplayRosterReferenceOwner(
        new CanonicalGameplayRosterReferenceRepository(dsl, policy),
        transactions,
        published,
        routes,
        admissions,
        recovery,
        meters);
  }

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      CanonicalPublishedPlayerRouteReadService published,
      CanonicalGameplayRosterReferenceOwner references,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        DevOperatorAction.NAMESPACE,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.GAME_SESSION_PRESEEDED_ROSTER_READ,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.of(methods(published, references)));
  }

  static ServerServiceDefinition methods(
      CanonicalPublishedPlayerRouteReadService published,
      CanonicalGameplayRosterReferenceOwner references) {
    var handler =
        CanonicalGameplayRosterOwnerReadGrpcAdapter.ordinaryPreseeded(published, references);
    return ServerServiceDefinition.builder(CanonicalGameplayRosterOwnerReadServiceGrpc.SERVICE_NAME)
        .addMethod(
            CanonicalGameplayRosterOwnerReadServiceGrpc
                .getGetCanonicalGameplayRosterOwnerReadMethod(),
            ServerCalls.asyncUnaryCall(handler::getCanonicalGameplayRosterOwnerRead))
        .addMethod(
            CanonicalGameplayRosterOwnerReadServiceGrpc
                .getGetPreseededActorAssignmentOwnerReadMethod(),
            ServerCalls.asyncUnaryCall(handler::getPreseededActorAssignmentOwnerRead))
        .addMethod(
            CanonicalGameplayRosterOwnerReadServiceGrpc
                .getGetCanonicalGameplayRosterReferenceMethod(),
            ServerCalls.asyncUnaryCall(handler::getCanonicalGameplayRosterReference))
        .build();
  }
}
