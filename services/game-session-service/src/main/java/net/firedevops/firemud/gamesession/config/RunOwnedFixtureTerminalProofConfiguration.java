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
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.AdminAuthorizationException;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadGrpcService;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadWorkloadGuard;
import net.firedevops.firemud.gamesession.v1.CanonicalInitialAdmissionOwnerProofReadServiceGrpc;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.grpc.server.GlobalServerInterceptor;

/** Fixture-only terminal readback; ordinary JWT and deployment settings are unchanged. */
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
  @GlobalServerInterceptor
  AuthTokenInterceptor runOwnedFixtureGrpcAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwtUtil,
      GrpcAuthProperties props,
      CanonicalInitialAdmissionOwnerReadWorkloadGuard guard) {
    return new FixtureTerminalProofInterceptor(
        jwtUtil, Set.copyOf(props.getPublicMethods()), guard);
  }

  static final class FixtureTerminalProofInterceptor extends AuthTokenInterceptor {
    private final CanonicalInitialAdmissionOwnerReadWorkloadGuard guard;

    FixtureTerminalProofInterceptor(
        JwtUtil jwtUtil,
        Set<String> ordinaryMethods,
        CanonicalInitialAdmissionOwnerReadWorkloadGuard guard) {
      super(jwtUtil, withExactFixtureMethod(ordinaryMethods));
      this.guard = guard;
    }

    private static Set<String> withExactFixtureMethod(Set<String> ordinaryMethods) {
      var methods = new HashSet<>(ordinaryMethods);
      methods.add(METHOD);
      return methods;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      if (METHOD.equals(call.getMethodDescriptor().getFullMethodName())) {
        if (headers.containsKey(AUTHORIZATION)) {
          return refuse(call);
        }
        try {
          guard.requireWorldManagementTransportPeer(
              GrpcPeerIdentity.fromSslSession(
                      call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
                  .orElse(null));
        } catch (AdminAuthorizationException unauthorized) {
          return refuse(call);
        }
      }
      return super.interceptCall(call, headers, next);
    }

    private static <ReqT, RespT> ServerCall.Listener<ReqT> refuse(ServerCall<ReqT, RespT> call) {
      call.close(
          Status.PERMISSION_DENIED.withDescription("Exact fixture World workload required"),
          new Metadata());
      return new ServerCall.Listener<>() {};
    }
  }
}
