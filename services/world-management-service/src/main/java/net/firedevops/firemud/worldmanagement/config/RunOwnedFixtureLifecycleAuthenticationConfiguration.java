package net.firedevops.firemud.worldmanagement.config;

import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.util.HashSet;
import java.util.Set;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.grpc.server.GlobalServerInterceptor;

/** Selects workload-only ingress for the two canonical fixture lifecycle operations. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
    havingValue = "true")
@ConditionalOnProperty(
    prefix = "firemud.auth.grpc",
    name = "interceptor-enabled",
    havingValue = "true",
    matchIfMissing = true)
class RunOwnedFixtureLifecycleAuthenticationConfiguration {
  private static final Set<String> FIXTURE_METHODS =
      Set.of(
          WorldManagementServiceGrpc.getPrepareWorldInstanceMethod().getFullMethodName(),
          WorldManagementServiceGrpc.getActivatePreparedWorldInstanceMethod().getFullMethodName());
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  @Bean
  @GlobalServerInterceptor
  AuthTokenInterceptor runOwnedFixtureLifecycleAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwtUtil, GrpcAuthProperties props) {
    return new FixtureLifecycleInterceptor(jwtUtil, Set.copyOf(props.getPublicMethods()));
  }

  static final class FixtureLifecycleInterceptor extends AuthTokenInterceptor {
    FixtureLifecycleInterceptor(JwtUtil jwtUtil, Set<String> ordinaryPublicMethods) {
      super(jwtUtil, withFixtureMethods(ordinaryPublicMethods));
    }

    private static Set<String> withFixtureMethods(Set<String> ordinaryPublicMethods) {
      var methods = new HashSet<>(ordinaryPublicMethods);
      methods.addAll(FIXTURE_METHODS);
      return methods;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      if (FIXTURE_METHODS.contains(call.getMethodDescriptor().getFullMethodName())) {
        boolean exactPeer =
            GrpcPeerIdentity.fromSslSession(
                    call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
                .map(GrpcPeerIdentity::uri)
                .filter(RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN::equals)
                .isPresent();
        if (headers.containsKey(AUTHORIZATION) || !exactPeer) {
          call.close(
              Status.PERMISSION_DENIED.withDescription(
                  "Exact fixture Game Session workload required"),
              new Metadata());
          return new ServerCall.Listener<>() {};
        }
      }
      // The lifecycle owner independently verifies the caller's pinned leaf and fixed evidence.
      return super.interceptCall(call, headers, next);
    }
  }
}
