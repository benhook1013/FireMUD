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
import net.firedevops.firemud.gamesession.service.GameSessionJwtReadinessReceiverEngine;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadGrpcService;
import net.firedevops.firemud.gamesession.service.impl.CanonicalInitialAdmissionOwnerReadWorkloadGuard;
import net.firedevops.firemud.gamesession.v1.CanonicalInitialAdmissionOwnerProofReadServiceGrpc;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.grpc.server.GlobalServerInterceptor;

/** Fixture-only terminal readback; ordinary JWT and deployment settings are unchanged. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "firemud.auth.grpc",
    name = "interceptor-enabled",
    havingValue = "true",
    matchIfMissing = true)
class RunOwnedFixtureTerminalProofConfiguration {
  private static final String FIXTURE = "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:false}";
  private static final String TERMINAL =
      FIXTURE
          + " and ${firemud.canonical-game-instance-launch-association-owner-read.enabled:false}";
  private static final String SIGNER =
      FIXTURE
          + " and ${FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED:false}"
          + " and @environment.matchesProfiles('installed-play-kind & !prod & !production')";
  private static final String SIGNER_METHOD =
      GameSessionJwtReadinessReceiverEngine.FULL_METHOD_NAME;
  private static final String METHOD =
      CanonicalInitialAdmissionOwnerProofReadServiceGrpc
          .getGetCanonicalInitialAdmissionOwnerProofMethod()
          .getFullMethodName();
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  @Bean
  @ConditionalOnExpression(TERMINAL)
  CanonicalInitialAdmissionOwnerReadWorkloadGuard runOwnedFixtureTerminalProofGuard(
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalStateException("Fixture terminal readback requires a workload namespace");
    }
    return new CanonicalInitialAdmissionOwnerReadWorkloadGuard(namespace);
  }

  @Bean
  @ConditionalOnExpression(TERMINAL)
  BindableService runOwnedFixtureTerminalProofReceiver(
      CanonicalInitialAdmissionRepository repository,
      CanonicalInitialAdmissionOwnerReadWorkloadGuard guard) {
    var receiver =
        CanonicalInitialAdmissionOwnerReadGrpcService.forRunOwnedFixture(repository, guard);
    return () -> ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor());
  }

  @Bean
  @GlobalServerInterceptor
  @ConditionalOnExpression("(" + TERMINAL + ") or (" + SIGNER + ")")
  AuthTokenInterceptor runOwnedFixtureGrpcAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwtUtil,
      GrpcAuthProperties props,
      ObjectProvider<CanonicalInitialAdmissionOwnerReadWorkloadGuard> guards,
      ObjectProvider<GameSessionInstalledSignerReadiness> signer) {
    return new FixtureTerminalProofInterceptor(
        jwtUtil,
        Set.copyOf(props.getPublicMethods()),
        guards.getIfAvailable(),
        signer.getIfAvailable());
  }

  static final class FixtureTerminalProofInterceptor extends AuthTokenInterceptor {
    private final CanonicalInitialAdmissionOwnerReadWorkloadGuard guard;
    private final GameSessionInstalledSignerReadiness signer;

    FixtureTerminalProofInterceptor(
        JwtUtil jwtUtil,
        Set<String> ordinaryMethods,
        CanonicalInitialAdmissionOwnerReadWorkloadGuard guard,
        GameSessionInstalledSignerReadiness signer) {
      super(jwtUtil, withExactFixtureMethods(ordinaryMethods, guard != null, signer != null));
      this.guard = guard;
      this.signer = signer;
    }

    private static Set<String> withExactFixtureMethods(
        Set<String> ordinaryMethods, boolean terminalEnabled, boolean signerEnabled) {
      var methods = new HashSet<>(ordinaryMethods);
      methods.remove(SIGNER_METHOD);
      if (terminalEnabled) {
        methods.add(METHOD);
      }
      if (signerEnabled) {
        methods.add(SIGNER_METHOD);
      }
      return methods;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      String method = call.getMethodDescriptor().getFullMethodName();
      if (SIGNER_METHOD.equals(method) && (signer == null || !signer.permits(call, headers))) {
        return refuse(call, "Exact installed Account workload required");
      }
      if (guard != null && METHOD.equals(method)) {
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
      return super.interceptCall(call, headers, next);
    }

    private static <ReqT, RespT> ServerCall.Listener<ReqT> refuse(
        ServerCall<ReqT, RespT> call, String description) {
      call.close(Status.PERMISSION_DENIED.withDescription(description), new Metadata());
      return new ServerCall.Listener<>() {};
    }
  }
}
