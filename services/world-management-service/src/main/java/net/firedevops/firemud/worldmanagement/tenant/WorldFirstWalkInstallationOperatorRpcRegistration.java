package net.firedevops.firemud.worldmanagement.tenant;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.StreamObserver;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.worldmanagement.tenant.WorldFirstWalkInstallationRegistry.Registration;
import net.firedevops.firemud.worldmanagement.v1.FirstWalkInstallationState;
import net.firedevops.firemud.worldmanagement.v1.ReadFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.RegisterFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.RevokeFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstallationOperatorServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Register, revoke and read for the install tool, on its own loopback or private listener. Only the
 * dedicated operator certificate is accepted; a service workload certificate is refused.
 */
public final class WorldFirstWalkInstallationOperatorRpcRegistration {
  static final String OPERATOR_URI =
      "spiffe://firemud/ns/playable-dev/sa/playable-dev-installation-operator";
  static final int MAX_REQUEST_BYTES = WorldFirstWalkInstallationArtifact.MAX_BYTES + 1024;
  private static final Context.Key<Boolean> VERIFIED =
      Context.key("world-first-walk-operator-verified-tls");
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  private WorldFirstWalkInstallationOperatorRpcRegistration() {}

  /** {@code operatorOnlyTrust} must hold only the operator CA. The caller starts and stops it. */
  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String privateAddress,
      KeyManagerFactory worldServerKeys,
      TrustManagerFactory operatorOnlyTrust,
      WorldFirstWalkInstallationRegistry registry) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        enabled, namespace, privateAddress);
    var factory =
        new BoundedGrpcServerFactory(
            privateAddress,
            List.of(),
            Objects.requireNonNull(worldServerKeys, "worldServerKeys"),
            Objects.requireNonNull(operatorOnlyTrust, "operatorOnlyTrust"),
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            MAX_REQUEST_BYTES);
    factory.addService(
        ServerInterceptors.interceptForward(new OperatorService(registry), new OperatorOnly()));
    return factory.createServer();
  }

  private static final class OperatorService
      extends WorldFirstWalkInstallationOperatorServiceGrpc
          .WorldFirstWalkInstallationOperatorServiceImplBase {
    private final WorldFirstWalkInstallationRegistry registry;

    OperatorService(WorldFirstWalkInstallationRegistry registry) {
      this.registry = Objects.requireNonNull(registry, "registry");
    }

    @Override
    public void registerFirstWalkInstallation(
        RegisterFirstWalkInstallationRequest wire,
        StreamObserver<FirstWalkInstallationState> observer) {
      answer(
          wire,
          observer,
          () -> state(registry.register(wire.getCanonicalArtifactBytes().toByteArray())));
    }

    @Override
    public void revokeFirstWalkInstallation(
        RevokeFirstWalkInstallationRequest wire,
        StreamObserver<FirstWalkInstallationState> observer) {
      answer(
          wire,
          observer,
          () -> state(registry.revoke(wire.getRevision(), wire.getArtifactDigest())));
    }

    @Override
    public void readFirstWalkInstallation(
        ReadFirstWalkInstallationRequest wire,
        StreamObserver<FirstWalkInstallationState> observer) {
      answer(
          wire,
          observer,
          () ->
              (wire.getArtifactDigest().isEmpty()
                      ? registry.readLatest()
                      : registry.read(wire.getArtifactDigest()))
                  .map(OperatorService::state)
                  .orElseGet(FirstWalkInstallationState::getDefaultInstance));
    }

    private static FirstWalkInstallationState state(Registration registration) {
      return FirstWalkInstallationState.newBuilder()
          .setPresent(true)
          .setRegistration(FirstWalkInstanceSourceCodec.toWire(registration.identity()))
          .setRevoked(registration.revoked())
          .setCanonicalArtifactBytes(ByteString.copyFrom(registration.artifact().exactBytes()))
          .build();
    }

    private static void answer(
        Message wire,
        StreamObserver<FirstWalkInstallationState> observer,
        Supplier<FirstWalkInstallationState> operation) {
      final FirstWalkInstallationState state;
      try {
        if (!Boolean.TRUE.equals(VERIFIED.get()) || !unattributed()) {
          throw Status.PERMISSION_DENIED.asRuntimeException();
        }
        if (!wire.getUnknownFields().asMap().isEmpty()) {
          throw new IllegalArgumentException("Closed operator request required");
        }
        state = operation.get();
      } catch (io.grpc.StatusRuntimeException refused) {
        observer.onError(refused);
        return;
      } catch (IllegalArgumentException malformed) {
        observer.onError(
            Status.INVALID_ARGUMENT.withDescription(malformed.getMessage()).asRuntimeException());
        return;
      } catch (RuntimeException unknown) {
        if (unknown instanceof WorldRuntimeInstallationRegistry.RegistryUnavailableException refused
            && !refused.storageUnavailable()) {
          observer.onError(
              Status.FAILED_PRECONDITION
                  .withDescription(refused.getMessage())
                  .asRuntimeException());
          return;
        }
        observer.onError(
            Status.UNAVAILABLE
                .withDescription("First-walk outcome unknown; read back before another change")
                .asRuntimeException());
        return;
      }
      observer.onNext(state);
      observer.onCompleted();
    }
  }

  /** Accepts the dedicated operator certificate only, with no other caller identity present. */
  static final class OperatorOnly implements ServerInterceptor {
    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
      if (headers.containsKey(AUTHORIZATION)
          || !unattributed()
          || !exactOperator(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION))) {
        call.close(
            Status.PERMISSION_DENIED.withDescription("Exact dedicated operator mTLS required"),
            new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return Contexts.interceptCall(
          Context.current().withValue(VERIFIED, Boolean.TRUE), call, headers, next);
    }
  }

  private static boolean unattributed() {
    return GrpcPeerIdentity.current() == null
        && !SessionContext.hasAuthenticatedCallerContext()
        && !SessionContext.isInternalService()
        && SessionContext.getServiceName() == null
        && SessionContext.getServiceInstanceId() == null
        && !TransactionSynchronizationManager.isActualTransactionActive()
        && !TransactionSynchronizationManager.isSynchronizationActive();
  }

  private static boolean exactOperator(SSLSession session) {
    if (session == null) return false;
    try {
      var peer = session.getPeerCertificates();
      return peer != null
          && peer.length > 0
          && peer[0] instanceof X509Certificate leaf
          && exactOperator(leaf);
    } catch (SSLPeerUnverifiedException unverified) {
      return false;
    }
  }

  /** Exactly one URI name, and it is the operator's. */
  static boolean exactOperator(X509Certificate leaf) {
    try {
      var names = leaf.getSubjectAlternativeNames();
      if (names == null) return false;
      var uris = names.stream().filter(name -> Integer.valueOf(6).equals(name.get(0))).toList();
      return uris.size() == 1 && OPERATOR_URI.equals(uris.get(0).get(1));
    } catch (CertificateParsingException malformed) {
      return false;
    }
  }
}
