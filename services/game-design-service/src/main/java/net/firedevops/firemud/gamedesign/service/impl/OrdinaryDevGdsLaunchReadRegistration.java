package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.account.StartSessionRedeemedOperationProjectionClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorGrpcCodec;
import net.firedevops.firemud.common.gamedesign.CompleteLaunchBindingEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamedesign.draft.GameDesignStartSessionLaunchDescriptorGrpcService;
import net.firedevops.firemud.gamedesign.draft.GameDesignStartSessionTemplateAssociationReadGrpcService;
import net.firedevops.firemud.gamedesign.publication.RealmPolicyPublicationGrpcService;
import net.firedevops.firemud.gamedesign.publication.RealmPolicyPublicationRepository;
import net.firedevops.firemud.gamedesign.publication.RealmPolicyPublicationService;
import net.firedevops.firemud.gamedesign.publication.StartSessionLaunchDescriptorProducer;
import net.firedevops.firemud.gamedesign.publication.StartSessionTemplateAssociationReadService;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import net.firedevops.firemud.gamedesign.service.CompleteLaunchBindingService;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GetCompleteLaunchBindingResponse;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Game Design's immutable evidence reads for one ordinary first-walk launch, for Game Session and,
 * for the retained launch descriptor, World. It publishes, drafts and authorizes nothing.
 */
public final class OrdinaryDevGdsLaunchReadRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;
  private static final String GAME_SESSION = "game-session-service";
  private static final String WORLD = "world-management-service";
  private static final String LAUNCH_PREFIX = "first-walk-launch-";

  private OrdinaryDevGdsLaunchReadRegistration() {}

  /**
   * {@code gameDesign} must have been composed with the pending World launch read authorizer;
   * without it World's complete-binding read stays denied.
   */
  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameDesignGrpcService gameDesign,
      CompleteLaunchBindingService completeBindings,
      PublishedReleaseBundleService releases,
      StartSessionRedeemedOperationProjectionClient accountProjections,
      ObjectMapper mapper) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    Objects.requireNonNull(gameDesign);
    Objects.requireNonNull(completeBindings);
    var associations =
        new StartSessionTemplateAssociationReadService(
            dsl, transactions, NAMESPACE, accountProjections, releases);
    var gameSessionRole = new OrdinaryDevGdsReadRoleGuard(GAME_SESSION);
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        NAMESPACE,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.GDS_FIRST_WALK_LAUNCH_READ,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.of(
            ServerInterceptors.interceptForward(
                AuthoredWorldSourceReadGrpcService.forOrdinaryLaunch(
                    new GameAuthoredWorldSourceRepository(dsl)),
                gameSessionRole),
            ServerInterceptors.interceptForward(
                new TenantIdentityGrpcService(
                    new GameTenantCreationRepository(dsl, new GameRepository(dsl)), NAMESPACE),
                gameSessionRole),
            ServerInterceptors.interceptForward(
                new RealmPolicyPublicationGrpcService(
                    new RealmPolicyPublicationService(
                        new RealmPolicyPublicationRepository(dsl), transactions),
                    NAMESPACE),
                gameSessionRole),
            ServerInterceptors.interceptForward(
                new GameDesignStartSessionTemplateAssociationReadGrpcService(
                    associations, NAMESPACE),
                gameSessionRole),
            ServerInterceptors.interceptForward(
                new GameDesignStartSessionLaunchDescriptorGrpcService(
                    new StartSessionLaunchDescriptorProducer(
                        dsl, transactions, NAMESPACE, associations, releases, mapper),
                    NAMESPACE),
                gameSessionRole),
            guardedLaunchDescriptors(gameDesign, completeBindings)));
  }

  static ServerServiceDefinition guardedLaunchDescriptors(
      GameDesignGrpcService gameDesign, CompleteLaunchBindingService completeBindings) {
    return ServerInterceptors.interceptForward(
        launchDescriptors(gameDesign, completeBindings),
        new OrdinaryDevGdsReadRoleGuard(GAME_SESSION, WORLD));
  }

  /** Only the three launch descriptor methods, never the rest of the Game Design service. */
  private static ServerServiceDefinition launchDescriptors(
      GameDesignGrpcService gameDesign, CompleteLaunchBindingService completeBindings) {
    return ServerServiceDefinition.builder(GameDesignServiceGrpc.SERVICE_NAME)
        .addMethod(
            GameDesignServiceGrpc.getResolveLaunchDescriptorMethod(),
            ServerCalls.asyncUnaryCall(gameDesign::resolveLaunchDescriptor))
        .addMethod(
            GameDesignServiceGrpc.getGetLaunchDescriptorMethod(),
            ServerCalls.asyncUnaryCall(gameDesign::getLaunchDescriptor))
        .addMethod(
            GameDesignServiceGrpc.getGetCompleteLaunchBindingMethod(),
            ServerCalls.asyncUnaryCall((request, observer) -> {
              var peer = GrpcPeerIdentity.current();
              if (peer != null && peer.isService(GAME_SESSION)) {
                readForGameSession(completeBindings, request, observer);
              } else {
                gameDesign.getCompleteLaunchBinding(request, observer);
              }
            }))
        .build();
  }

  /**
   * Game Session resolved this descriptor itself and reads the same descriptor with its release
   * attestation before it creates the STARTING instance, so no pending World operation exists yet.
   */
  private static void readForGameSession(
      CompleteLaunchBindingService completeBindings,
      GetLaunchDescriptorRequest request,
      StreamObserver<GetCompleteLaunchBindingResponse> observer) {
    final UUID readId;
    final UUID tenantId;
    try {
      readId = UUID.fromString(request.getRequestId());
      tenantId = UUID.fromString(request.getCanonicalTenantId());
      if (!readId.toString().equals(request.getRequestId())
          || !tenantId.toString().equals(request.getCanonicalTenantId())
          || readId.equals(new UUID(0L, 0L))
          || tenantId.equals(new UUID(0L, 0L))
          || request.hasWorldPendingOperation()
          || !request.getControlPlaneRequestId().startsWith(LAUNCH_PREFIX)
          || !request.getUnknownFields().asMap().isEmpty()) {
        throw new IllegalArgumentException("Exact ordinary launch selector required");
      }
    } catch (IllegalArgumentException malformed) {
      observer.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Exact ordinary launch binding selector required")
              .asRuntimeException());
      return;
    }
    final GetCompleteLaunchBindingResponse response;
    try {
      var binding =
          completeBindings.getCompleteLaunchBinding(
              readId,
              tenantId,
              request.getWorldSlug(),
              request.getControlPlaneRequestId(),
              request.getExpectedRequestDigest(),
              request.getExpectedResultDigest());
      if (!NAMESPACE.equals(binding.descriptor().targetNamespace())) {
        throw new IllegalArgumentException("Launch descriptor belongs to another namespace");
      }
      response =
          AuthoredWorldLaunchDescriptorGrpcCodec.toCompleteResponse(
              request,
              new CompleteLaunchBindingEvidence(
                  binding.descriptor(), binding.releaseAttestation()));
    } catch (RuntimeException failure) {
      boolean unavailable =
          GameDesignGrpcService.storageUnavailable(
              failure, failure instanceof org.springframework.transaction.TransactionException);
      observer.onError(
          (unavailable ? Status.UNAVAILABLE : Status.FAILED_PRECONDITION)
              .withDescription("Exact ordinary launch binding is unavailable")
              .asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }
}
