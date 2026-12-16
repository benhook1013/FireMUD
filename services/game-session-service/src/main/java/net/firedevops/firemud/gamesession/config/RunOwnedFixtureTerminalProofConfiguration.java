package net.firedevops.firemud.gamesession.config;

import io.grpc.BindableService;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import java.util.HashSet;
import java.util.Set;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.AdminAuthorizationException;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.service.GameSessionFixtureJwtReadinessReceiver;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadGrpcService;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadWorkloadGuard;
import net.firedevops.firemud.gamesession.v1.CanonicalInitialAdmissionOwnerProofReadServiceGrpc;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;

/** Exact workload-authenticated methods on the run-owned fixture gRPC listener. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression(
    "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:false}"
        + " and ${firemud.canonical-game-instance-launch-association-owner-read.enabled:false}")
@ConditionalOnProperty(
    prefix = "firemud.auth.grpc",
    name = "interceptor-enabled",
    havingValue = "true",
    matchIfMissing = true)
class RunOwnedFixtureTerminalProofConfiguration {
  private static final String METHOD =
      CanonicalInitialAdmissionOwnerProofReadServiceGrpc
          .getGetCanonicalInitialAdmissionOwnerProofMethod()
          .getFullMethodName();
  private static final String AUTHENTIC_READINESS_OPT_IN =
      "${FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED:false}"
          + " and ${firemud.pre-v1.gate-waivers.enabled:false}";
  private static final int FIXTURE_MAX_CONTROL_UI_TENANT_SCOPES = 1;
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  @Bean
  CanonicalInitialAdmissionOwnerReadWorkloadGuard runOwnedFixtureTerminalProofGuard(
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalStateException("Fixture terminal readback requires a workload namespace");
    }
    return new CanonicalInitialAdmissionOwnerReadWorkloadGuard(namespace);
  }

  @Bean
  BindableService runOwnedFixtureTerminalProofReceiver(
      CanonicalInitialAdmissionRepository repository,
      CanonicalInitialAdmissionOwnerReadWorkloadGuard guard) {
    var receiver =
        CanonicalInitialAdmissionOwnerReadGrpcService.forRunOwnedFixture(repository, guard);
    return () -> ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor());
  }

  @Bean
  @ConditionalOnExpression(AUTHENTIC_READINESS_OPT_IN)
  GameSessionJwtReadinessProbeOwnerWorkloadGuard runOwnedFixtureJwtReadinessGuard(
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return new GameSessionJwtReadinessProbeOwnerWorkloadGuard(namespace);
  }

  @Bean
  @ConditionalOnExpression(AUTHENTIC_READINESS_OPT_IN)
  BindableService runOwnedFixtureJwtReadinessReceiver(
      Environment environment,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${spring.grpc.server.ssl.enabled:false}") boolean tlsEnabled,
      @Value("${spring.grpc.server.ssl.bundle:}") String serverBundle,
      @Value("${spring.grpc.server.ssl.client-auth:}") String clientAuth,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      SslBundles sslBundles) {
    var fixture = PreV1GateWaivers.from(environment);
    if (runId.isBlank()
        || !tlsEnabled
        || !"firemud-grpc".equals(serverBundle)
        || !"REQUIRE".equalsIgnoreCase(clientAuth)) {
      throw new IllegalStateException("Fixture JWT readiness requires a run-owned mTLS listener");
    }
    return GameSessionFixtureJwtReadinessReceiver.explicitRegistration(
        fixture,
        namespace,
        endpoints,
        tls,
        channels,
        sslBundles,
        FIXTURE_MAX_CONTROL_UI_TENANT_SCOPES);
  }

  @Bean
  @GlobalServerInterceptor
  AuthTokenInterceptor runOwnedFixtureGrpcAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwtUtil,
      GrpcAuthProperties props,
      CanonicalInitialAdmissionOwnerReadWorkloadGuard guard,
      ObjectProvider<GameSessionJwtReadinessProbeOwnerWorkloadGuard> readinessGuard) {
    return new FixtureTerminalProofInterceptor(
        jwtUtil, Set.copyOf(props.getPublicMethods()), guard, readinessGuard.getIfAvailable());
  }

  static final class FixtureTerminalProofInterceptor extends AuthTokenInterceptor {
    private final CanonicalInitialAdmissionOwnerReadWorkloadGuard guard;
    private final GameSessionJwtReadinessProbeOwnerWorkloadGuard readinessGuard;

    FixtureTerminalProofInterceptor(
        JwtUtil jwtUtil,
        Set<String> ordinaryMethods,
        CanonicalInitialAdmissionOwnerReadWorkloadGuard guard,
        GameSessionJwtReadinessProbeOwnerWorkloadGuard readinessGuard) {
      super(jwtUtil, withExactFixtureMethods(ordinaryMethods, readinessGuard != null));
      this.guard = guard;
      this.readinessGuard = readinessGuard;
    }

    private static Set<String> withExactFixtureMethods(
        Set<String> ordinaryMethods, boolean readinessEnabled) {
      var methods = new HashSet<>(ordinaryMethods);
      methods.add(METHOD);
      if (readinessEnabled) {
        methods.add(GameSessionJwtReadinessProbeOwnerWorkloadGuard.METHOD_NAME);
      }
      return methods;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      String method = call.getMethodDescriptor().getFullMethodName();
      if (METHOD.equals(method)) {
        if (headers.containsKey(AUTHORIZATION)) {
          return refuse(call, "Exact fixture World workload required");
        }
        try {
          guard.requireWorldManagementTransportPeer(
              GrpcPeerIdentity.fromSslSession(
                      call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
                  .orElse(null));
        } catch (AdminAuthorizationException unauthorized) {
          return refuse(call, "Exact fixture World workload required");
        }
      }
      if (readinessGuard != null
          && GameSessionJwtReadinessProbeOwnerWorkloadGuard.METHOD_NAME.equals(method)) {
        if (headers.containsKey(AUTHORIZATION)) {
          return refuse(call, "Exact fixture Account workload required");
        }
        try {
          readinessGuard.requireAccountTransportPeer(
              method,
              GrpcPeerIdentity.fromSslSession(
                      call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
                  .orElse(null));
        } catch (
            GameSessionJwtReadinessProbeOwnerWorkloadGuard.ReceiverCallerDeniedException denied) {
          return refuse(call, "Exact fixture Account workload required");
        }
      }
      return super.interceptCall(call, headers, next);
    }

    private static <ReqT, RespT> ServerCall.Listener<ReqT> refuse(
        ServerCall<ReqT, RespT> call, String description) {
      call.close(Status.PERMISSION_DENIED.withDescription(description), new Metadata());
      return new ServerCall.Listener<>() {};
    }
  }
}
