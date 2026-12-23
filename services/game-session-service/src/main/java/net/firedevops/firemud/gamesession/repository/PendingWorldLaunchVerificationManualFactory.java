package net.firedevops.firemud.gamesession.repository;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.ServerCalls;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameInstanceLaunchAssociationReadGrpcService;
import net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc;
import org.jooq.DSLContext;

/** Explicit private method-only receiver; never registers with the default or LOGIN gRPC server. */
public final class PendingWorldLaunchVerificationManualFactory {
  private PendingWorldLaunchVerificationManualFactory() {}

  /**
   * Creates an unstarted private mTLS server over the actual pending Game Session owner, using the
   * caller's shared observability interceptors explicitly because this is not a Spring
   * registration.
   */
  public static Server createUnregisteredServer(
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      DSLContext dsl,
      String workloadNamespace,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    Objects.requireNonNull(address, "Private Game Session gRPC address required");
    if (address.regionMatches(true, 0, "unix:", 0, 5)) {
      throw new IllegalArgumentException("Private Game Session mTLS server requires a TCP address");
    }
    Objects.requireNonNull(keys, "Private Game Session mTLS key manager required");
    Objects.requireNonNull(trust, "Private Game Session mTLS trust manager required");
    Objects.requireNonNull(logging, "Private Game Session shared logging required");
    Objects.requireNonNull(metrics, "Private Game Session shared metrics required");
    Objects.requireNonNull(tracing, "Private Game Session shared tracing required");
    var receiver =
        new CanonicalGameInstanceLaunchAssociationReadGrpcService(
            new CanonicalGameInstanceLaunchAssociationRepository(dsl, workloadNamespace),
            workloadNamespace);
    var method = GameSessionControlPlaneServiceGrpc.getVerifyPendingWorldLaunchReadMethod();
    var privateService =
        ServerServiceDefinition.builder(GameSessionControlPlaneServiceGrpc.SERVICE_NAME)
            .addMethod(method, ServerCalls.asyncUnaryCall(receiver::verifyPendingWorldLaunchRead))
            .build();
    var policy = GrpcRequestBytePolicy.ordinary();
    var factory =
        new BoundedGrpcServerFactory(
            address,
            List.of(),
            keys,
            trust,
            TlsServerCredentials.ClientAuth.REQUIRE,
            policy,
            policy.transportMaximumBytes());
    factory.addService(
        ServerInterceptors.interceptForward(
            privateService, tracing, logging, metrics, new GrpcPeerIdentityInterceptor()));
    return factory.createServer();
  }
}
