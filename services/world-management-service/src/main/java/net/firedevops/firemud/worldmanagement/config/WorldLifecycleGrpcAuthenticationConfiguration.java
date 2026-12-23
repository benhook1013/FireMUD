package net.firedevops.firemud.worldmanagement.config;

import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldRuntimeFamilyCatalogReadServiceGrpc;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;

/** Exact workload-only lifecycle authorization; never a public application-token exception. */
@Configuration(proxyBeanMethods = false)
public class WorldLifecycleGrpcAuthenticationConfiguration {
  static final Set<String> LIFECYCLE_METHODS =
      Set.of(
          WorldManagementServiceGrpc.getPrepareWorldInstanceMethod().getFullMethodName(),
          WorldManagementServiceGrpc.getActivatePreparedWorldInstanceMethod().getFullMethodName(),
          WorldManagementServiceGrpc.getFailPreparedWorldInstanceMethod().getFullMethodName(),
          WorldManagementServiceGrpc.getTerminateWorldInstanceMethod().getFullMethodName());
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  @Bean
  @GlobalServerInterceptor
  @ConditionalOnProperty(
      prefix = "firemud.auth.grpc",
      name = "interceptor-enabled",
      havingValue = "true",
      matchIfMissing = true)
  AuthTokenInterceptor worldGrpcAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwt,
      GrpcAuthProperties auth,
      Environment environment,
      ObjectProvider<RunOwnedCanonicalWorldLaunchEvidenceProvider> fixtureEvidence,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    Set<String> ordinary = Set.copyOf(auth.getPublicMethods());
    if (environment.matchesProfiles(RunOwnedRuntimeCatalogTransport.PROFILE)
        && environment.getProperty(
            "firemud.smoke.kind-runtime-catalog.enabled", Boolean.class, false)) {
      // Preserve the existing run-owned catalog transport and fixture-only method scope.
      boolean installedLifecycle =
          environment.matchesProfiles(
                  "installed-play-kind & run-owned-kind-world-installation & !production")
              && fixtureEvidence.stream()
                  .anyMatch(RunOwnedCanonicalWorldLaunchEvidenceProvider::isEnabled);
      return new RunOwnedRuntimeCatalogTransport(
          jwt,
          ordinary,
          WorldRuntimeFamilyCatalogReadServiceGrpc.getReadWorldRuntimeFamilyCatalogMethod()
              .getFullMethodName(),
          namespace,
          installedLifecycle
              ? Map.of(
                  WorldManagementServiceGrpc.getPrepareWorldInstanceMethod().getFullMethodName(),
                  "game-session-service",
                  WorldManagementServiceGrpc.getActivatePreparedWorldInstanceMethod()
                      .getFullMethodName(),
                  "game-session-service")
              : Map.of());
    }
    return ordinaryTransport(jwt, ordinary, namespace);
  }

  static AuthTokenInterceptor ordinaryTransport(
      JwtUtil jwt, Set<String> ordinary, String namespace) {
    if (!Collections.disjoint(ordinary, LIFECYCLE_METHODS)) {
      throw new IllegalArgumentException("World lifecycle methods cannot be public methods");
    }
    var workloadMethods = new HashSet<>(ordinary);
    workloadMethods.addAll(LIFECYCLE_METHODS);
    return new AuthTokenInterceptor(jwt, workloadMethods) {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        if (LIFECYCLE_METHODS.contains(call.getMethodDescriptor().getFullMethodName())) {
          if (headers.containsKey(AUTHORIZATION)) {
            return refuse(call, Status.PERMISSION_DENIED);
          }
          var peer =
              GrpcPeerIdentity.fromSslSession(
                  call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
          if (peer.isEmpty()) {
            return refuse(call, Status.UNAUTHENTICATED);
          }
          if (!GrpcPeerIdentity.isValidNamespace(namespace)
              || !("spiffe://firemud/ns/" + namespace + "/sa/game-session-service")
                  .equals(peer.orElseThrow().uri())) {
            return refuse(call, Status.PERMISSION_DENIED);
          }
        }
        // Existing World owner methods independently recheck the workload identity in context.
        return super.interceptCall(call, headers, next);
      }
    };
  }

  private static <ReqT, RespT> ServerCall.Listener<ReqT> refuse(
      ServerCall<ReqT, RespT> call, Status status) {
    call.close(
        status.withDescription(
            "World lifecycle requires the exact Game Session mTLS peer without Authorization"),
        new Metadata());
    return new ServerCall.Listener<>() {};
  }
}
