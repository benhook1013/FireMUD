package net.firedevops.firemud.common.security;

import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.TlsServerCredentials;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevReviewedDraftPhaseCredentials;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcKeepAlivePolicy;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.OrdinaryDevPublicationRequestPolicies;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import org.springframework.grpc.server.ServerBuilderCustomizer;

/** Explicit default-off private authoring listener; no public discovery or listener startup. */
public final class OrdinaryDevAuthoringPrivateServerFactory {
  public enum Purpose {
    WORLD,
    GDS_TENANT_CREATION,
    GDS_DRAFT_SOURCE_DELIVERY,
    GDS_SOURCE_READ,
    WORLD_FIRST_WALK_READ,
    WORLD_FIRST_WALK_PLAYER,
    GAME_SESSION_FIRST_WALK_MOVEMENT_DISPATCH,
    WORLD_FIRST_WALK_LOOK,
    ENTITY_FIRST_WALK_LOOK,
    GAME_LOGIC_FIRST_WALK_LOOK,
    WORLD_FIRST_WALK_LAUNCH,
    GDS_FIRST_WALK_LAUNCH_READ,
    GAME_SESSION_FIRST_WALK_LAUNCH_READ,
    ACCOUNT_FIRST_WALK_LAUNCH_PROTECTION,
    GDS_REVIEWED_DRAFT,
    ACCOUNT_DRAFT_ORDER,
    ACCOUNT_PUBLICATION,
    GDS_PUBLICATION,
    GAME_LOGIC_PUBLICATION,
    ENTITY_PUBLICATION,
    AUTOMATION_PUBLICATION,
    ENTITY_PRESEEDED_ASSIGNMENT,
    GAME_SESSION_PRESEEDED_ROSTER_READ,
    GAME_SESSION_ASSIGNMENT_SOURCE_READ
  }

  private static final Pattern ADDRESS =
      Pattern.compile(
          "(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\."
              + "(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2}):([1-9][0-9]{0,4})");

  private OrdinaryDevAuthoringPrivateServerFactory() {}

  public static void requirePrivateBinding(boolean enabled, String namespace, String address) {
    if (!enabled || !DevOperatorAction.NAMESPACE.equals(namespace) || address == null) {
      throw new IllegalArgumentException(
          "Explicit dedicated ordinary dev authoring listener required");
    }
    var match = ADDRESS.matcher(address);
    if (!match.matches()) throw invalidAddress();
    int first = Integer.parseInt(match.group(1));
    int second = Integer.parseInt(match.group(2));
    int third = Integer.parseInt(match.group(3));
    int fourth = Integer.parseInt(match.group(4));
    int port = Integer.parseInt(match.group(5));
    boolean privateAddress =
        first == 10
            || (first == 172 && second >= 16 && second <= 31)
            || (first == 192 && second == 168)
            || (first == 127 && second == 0 && third == 0 && fourth == 1);
    if (!privateAddress || second > 255 || third > 255 || fourth > 255 || port > 65535) {
      throw invalidAddress();
    }
  }

  private static IllegalArgumentException invalidAddress() {
    return new IllegalArgumentException("Explicit private literal IPv4 and port required");
  }

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      Purpose purpose,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      List<ServerServiceDefinition> exactMethods) {
    requirePrivateBinding(enabled, namespace, address);
    Objects.requireNonNull(keys);
    Objects.requireNonNull(trust);
    Objects.requireNonNull(logging);
    Objects.requireNonNull(metrics);
    Objects.requireNonNull(tracing);
    var policy =
        switch (Objects.requireNonNull(purpose)) {
          case WORLD -> GrpcRequestBytePolicy.ordinaryDevWorldAuthoring();
          case GDS_TENANT_CREATION -> GrpcRequestBytePolicy.ordinaryDevGdsTenantCreation();
          case GDS_DRAFT_SOURCE_DELIVERY ->
              GrpcRequestBytePolicy.ordinaryDevGdsDraftSourceDelivery();
          case GDS_SOURCE_READ -> GrpcRequestBytePolicy.ordinaryDevGdsSourceReads();
          case WORLD_FIRST_WALK_READ -> GrpcRequestBytePolicy.ordinaryFirstWalkWorldReads();
          case WORLD_FIRST_WALK_PLAYER -> GrpcRequestBytePolicy.ordinaryFirstWalkWorldPlayer();
          case GAME_SESSION_FIRST_WALK_MOVEMENT_DISPATCH ->
              GrpcRequestBytePolicy.ordinaryFirstWalkGameSessionMovementDispatch();
          case WORLD_FIRST_WALK_LOOK -> GrpcRequestBytePolicy.ordinaryFirstWalkWorldLook();
          case ENTITY_FIRST_WALK_LOOK -> GrpcRequestBytePolicy.ordinaryFirstWalkEntityLook();
          case GAME_LOGIC_FIRST_WALK_LOOK -> GrpcRequestBytePolicy.ordinaryFirstWalkGameLogicLook();
          case WORLD_FIRST_WALK_LAUNCH -> GrpcRequestBytePolicy.ordinaryFirstWalkWorldLaunch();
          case GDS_FIRST_WALK_LAUNCH_READ ->
              GrpcRequestBytePolicy.ordinaryFirstWalkGameDesignLaunchReads();
          case GAME_SESSION_FIRST_WALK_LAUNCH_READ ->
              GrpcRequestBytePolicy.ordinaryFirstWalkGameSessionLaunchReads();
          case ACCOUNT_FIRST_WALK_LAUNCH_PROTECTION ->
              GrpcRequestBytePolicy.ordinaryFirstWalkAccountLaunchProtections();
          case ENTITY_PRESEEDED_ASSIGNMENT ->
              GrpcRequestBytePolicy.ordinaryDevEntityPreseededAssignment();
          case GAME_SESSION_PRESEEDED_ROSTER_READ ->
              GrpcRequestBytePolicy.ordinaryDevGameSessionPreseededRosterReads();
          case GAME_SESSION_ASSIGNMENT_SOURCE_READ ->
              GrpcRequestBytePolicy.ordinaryDevGameSessionAssignmentSource();
          case GDS_REVIEWED_DRAFT -> GrpcRequestBytePolicy.ordinaryDevGdsReviewedDraft();
          case ACCOUNT_DRAFT_ORDER -> GrpcRequestBytePolicy.ordinaryDevAccountDraftOrder();
          case ACCOUNT_PUBLICATION -> OrdinaryDevPublicationRequestPolicies.account();
          case GDS_PUBLICATION -> OrdinaryDevPublicationRequestPolicies.gameDesign();
          case GAME_LOGIC_PUBLICATION -> OrdinaryDevPublicationRequestPolicies.gameLogic();
          case ENTITY_PUBLICATION -> OrdinaryDevPublicationRequestPolicies.entity();
          case AUTOMATION_PUBLICATION -> OrdinaryDevPublicationRequestPolicies.automation();
        };
    // Only these purposes carry a creator credential in protected metadata; every other
    // private listener keeps the transport's smaller default.
    List<ServerBuilderCustomizer<NettyServerBuilder>> customizers =
        switch (purpose) {
          case GDS_REVIEWED_DRAFT, ACCOUNT_DRAFT_ORDER, ACCOUNT_PUBLICATION ->
              List.of(
                  GrpcKeepAlivePolicy::configureServer,
                  builder ->
                      builder.maxInboundMetadataSize(
                          DevReviewedDraftPhaseCredentials.MAX_METADATA_BYTES));
          // The shared clients ping idle connections; a listener that does not permit it drops
          // them.
          default -> List.of(GrpcKeepAlivePolicy::configureServer);
        };
    policy.requireExactlyRegistered(exactMethods);
    var factory =
        new BoundedGrpcServerFactory(
            address,
            customizers,
            keys,
            trust,
            TlsServerCredentials.ClientAuth.REQUIRE,
            policy,
            policy.transportMaximumBytes());
    for (var service : exactMethods) {
      factory.addService(
          ServerInterceptors.interceptForward(
              service,
              new GrpcPeerIdentityInterceptor(),
              new WorkloadOnly(),
              tracing,
              logging,
              metrics));
    }
    return factory.createServer();
  }

  private static final class WorkloadOnly implements ServerInterceptor {
    private static final Metadata.Key<String> AUTHORIZATION =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
      var peer = GrpcPeerIdentity.current();
      if (peer == null
          || !DevOperatorAction.NAMESPACE.equals(peer.namespace())
          || headers.containsKey(AUTHORIZATION)
          || SessionContext.hasAuthenticatedCallerContext()
          || SessionContext.isInternalService()
          || SessionContext.getServiceName() != null
          || SessionContext.getServiceInstanceId() != null) {
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
      // The existing method-specific owner additionally enforces exact role and target scope.
      return next.startCall(call, headers);
    }
  }
}
