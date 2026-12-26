package net.firedevops.firemud.gamesession.service.impl;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayBindingInventoryRepository;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayAdmissionDecisionReadServiceGrpc;

/**
 * The two published-realm reads Account needs to prepare a first-walk assignment. No decision read
 * and no mutation is registered.
 */
public final class OrdinaryFirstWalkAssignmentSourceRegistration {
  private OrdinaryFirstWalkAssignmentSourceRegistration() {}

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      CanonicalGameplayBindingInventoryRepository repository,
      CanonicalPlayerRouteReadService routes,
      CanonicalPublishedPlayerRouteReadService published,
      CanonicalGameInstanceLaunchAssociationRepository launches,
      GrpcFirstWalkInstanceSourceClient world,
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
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.GAME_SESSION_ASSIGNMENT_SOURCE_READ,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.of(methods(repository, routes, published, launches, world)));
  }

  static ServerServiceDefinition methods(
      CanonicalGameplayBindingInventoryRepository repository,
      CanonicalPlayerRouteReadService routes,
      CanonicalPublishedPlayerRouteReadService published,
      CanonicalGameInstanceLaunchAssociationRepository launches,
      GrpcFirstWalkInstanceSourceClient world) {
    var handler =
        CanonicalGameplayAdmissionDecisionReadGrpcService.ordinaryFirstWalkSource(
            repository, routes, published, launches, Objects.requireNonNull(world));
    return ServerServiceDefinition.builder(
            CanonicalGameplayAdmissionDecisionReadServiceGrpc.SERVICE_NAME)
        .addMethod(
            CanonicalGameplayAdmissionDecisionReadServiceGrpc
                .getListVisiblePublicProductionAdmissionTargetsMethod(),
            ServerCalls.asyncUnaryCall(handler::listVisiblePublicProductionAdmissionTargets))
        .addMethod(
            CanonicalGameplayAdmissionDecisionReadServiceGrpc
                .getGetPublishedRealmAdmissionOwnerReadMethod(),
            ServerCalls.asyncUnaryCall(handler::getPublishedRealmAdmissionOwnerRead))
        .build();
  }
}
