package net.firedevops.firemud.worldmanagement.config;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.io.IOException;
import java.util.Set;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationManualFactory;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationManualFactory.Components;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationManualFactory.MovementBinding;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociationRepository;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.transaction.PlatformTransactionManager;

/** Composes canonical movement on the opted-in, protected Kind World installation. */
@Configuration(proxyBeanMethods = false)
@Profile("installed-play-kind & run-owned-kind-world-installation & !prod & !production")
@ConditionalOnProperty(name = "firemud.world.installed-movement.enabled", havingValue = "true")
class InstalledCanonicalPlayerMovementConfiguration {
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private static final Set<String> MOVEMENT_METHODS =
      Set.of(
          CanonicalPlayerMovementServiceGrpc.getReadMovementRouteMethod().getFullMethodName(),
          CanonicalPlayerMovementServiceGrpc.getCommitMovementMethod().getFullMethodName(),
          CanonicalPlayerMovementServiceGrpc.getReadMovementReceiptMethod().getFullMethodName(),
          CanonicalPlayerMovementServiceGrpc.getSettleMovementMethod().getFullMethodName());

  @Bean
  @GlobalServerInterceptor
  ServerInterceptor installedMovementWorkloadOnlyInterceptor() {
    return new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        if (MOVEMENT_METHODS.contains(call.getMethodDescriptor().getFullMethodName())
            && headers.containsKey(AUTHORIZATION)) {
          call.close(
              Status.PERMISSION_DENIED.withDescription(
                  "World movement accepts only the authenticated workload identity"),
              new Metadata());
          return new ServerCall.Listener<>() {};
        }
        return next.startCall(call, headers);
      }
    };
  }

  @Bean(destroyMethod = "close")
  Components installedMovementLocationComponents(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldCanonicalInstanceAssociationRepository associations,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      GrpcAuthProperties auth,
      Environment environment,
      @Value("${firemud.grpc.workload-namespace:}") String namespace)
      throws IOException {
    if (PreV1GateWaivers.from(environment).enabled() || !"dev".equals(namespace)) {
      throw new IllegalStateException("Installed movement requires waiver-free dev Kind World");
    }
    if (!auth.isInterceptorEnabled() || !auth.getPublicMethods().containsAll(MOVEMENT_METHODS)) {
      throw new IllegalStateException(
          "Installed movement requires the exact workload-only movement methods in gRPC auth");
    }
    return CanonicalInitialPlayerLocationManualFactory.create(
        namespace, dsl, transactions, associations, endpoints, tls, channels);
  }

  @Bean(destroyMethod = "close")
  MovementBinding installedMovementBinding(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      @Qualifier("installedMovementLocationComponents") Components location,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      @Value("${firemud.grpc.workload-namespace:}") String namespace)
      throws IOException {
    return CanonicalInitialPlayerLocationManualFactory.createMovement(
        namespace, dsl, transactions, location.locationOwner(), endpoints, tls, channels);
  }
}
