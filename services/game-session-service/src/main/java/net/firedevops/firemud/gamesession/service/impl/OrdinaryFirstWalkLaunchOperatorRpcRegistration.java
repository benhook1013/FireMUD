package net.firedevops.firemud.gamesession.service.impl;

import com.google.protobuf.ByteString;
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
import java.util.UUID;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.service.OrdinaryFirstWalkLaunchCoordinator;
import net.firedevops.firemud.gamesession.service.OrdinaryFirstWalkLaunchCoordinator.Launched;
import net.firedevops.firemud.gamesession.v1.FirstWalkLaunchOperatorServiceGrpc;
import net.firedevops.firemud.gamesession.v1.LaunchFirstWalkRealmRequest;
import net.firedevops.firemud.gamesession.v1.LaunchFirstWalkRealmResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The install tool's one launch call, on its own loopback listener. Only the dedicated operator
 * certificate is accepted, and it carries no permission: the named operation must be a creator's
 * current hold in Account.
 */
public final class OrdinaryFirstWalkLaunchOperatorRpcRegistration {
  static final String OPERATOR_URI =
      "spiffe://firemud/ns/playable-dev/sa/playable-dev-installation-operator";
  private static final int MAX_REQUEST_BYTES = 256;
  private static final Logger LOG =
      LoggerFactory.getLogger(OrdinaryFirstWalkLaunchOperatorRpcRegistration.class);
  private static final Context.Key<Boolean> VERIFIED =
      Context.key("first-walk-launch-operator-verified-tls");
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  private OrdinaryFirstWalkLaunchOperatorRpcRegistration() {}

  /** {@code operatorOnlyTrust} must hold only the operator CA. The caller starts and stops it. */
  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String loopbackAddress,
      KeyManagerFactory gameSessionServerKeys,
      TrustManagerFactory operatorOnlyTrust,
      OrdinaryFirstWalkLaunchCoordinator coordinator) {
    Objects.requireNonNull(coordinator, "coordinator");
    return createUnstarted(
        enabled,
        namespace,
        loopbackAddress,
        gameSessionServerKeys,
        operatorOnlyTrust,
        coordinator::launch);
  }

  static Server createUnstarted(
      boolean enabled,
      String namespace,
      String loopbackAddress,
      KeyManagerFactory gameSessionServerKeys,
      TrustManagerFactory operatorOnlyTrust,
      Function<UUID, Launched> launch) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        enabled, namespace, loopbackAddress);
    if (!loopbackAddress.startsWith("127.0.0.1:")) {
      throw new IllegalArgumentException("Launch operator listener must be loopback");
    }
    var factory =
        new BoundedGrpcServerFactory(
            loopbackAddress,
            List.of(),
            Objects.requireNonNull(gameSessionServerKeys, "gameSessionServerKeys"),
            Objects.requireNonNull(operatorOnlyTrust, "operatorOnlyTrust"),
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            MAX_REQUEST_BYTES);
    factory.addService(
        ServerInterceptors.interceptForward(new OperatorService(launch), new OperatorOnly()));
    return factory.createServer();
  }

  private static final class OperatorService
      extends FirstWalkLaunchOperatorServiceGrpc.FirstWalkLaunchOperatorServiceImplBase {
    private final Function<UUID, Launched> launch;

    OperatorService(Function<UUID, Launched> launch) {
      this.launch = launch;
    }

    @Override
    public void launchFirstWalkRealm(
        LaunchFirstWalkRealmRequest wire, StreamObserver<LaunchFirstWalkRealmResponse> observer) {
      if (!Boolean.TRUE.equals(VERIFIED.get()) || !unattributed()) {
        observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
        return;
      }
      final UUID operation;
      try {
        operation = UUID.fromString(wire.getOperatorOperationId());
        if (wire.getSchemaVersion() != 1
            || !wire.getUnknownFields().asMap().isEmpty()
            || operation.equals(new UUID(0L, 0L))
            || !operation.toString().equals(wire.getOperatorOperationId())) {
          throw new IllegalArgumentException("Exact operator operation required");
        }
      } catch (IllegalArgumentException malformed) {
        observer.onError(
            Status.INVALID_ARGUMENT
                .withDescription("Exact operator operation required")
                .asRuntimeException());
        return;
      }
      final LaunchFirstWalkRealmResponse response;
      try {
        var launched = launch.apply(operation);
        response =
            LaunchFirstWalkRealmResponse.newBuilder()
                .setSchemaVersion(1)
                .setOperatorOperationId(operation.toString())
                .setCanonicalLaunchReceipt(ByteString.copyFrom(launched.receipt().canonicalBytes()))
                .setReceiptDigest(launched.receipt().digest())
                .setIssuerAnchorDigest(launched.issuer().anchorDigest())
                .setIssuerLiveEpoch(launched.issuer().liveEpoch())
                .build();
      } catch (RuntimeException unfinished) {
        // The cause stays in this service's log. Some launches can never finish, so the caller only
        // learns that calling again does no harm.
        LOG.warn("First-walk launch {} did not finish", operation, unfinished);
        observer.onError(
            Status.UNAVAILABLE
                .withDescription(
                    "First-walk launch unfinished; repeating the same operation is safe")
                .asRuntimeException());
        return;
      }
      observer.onNext(response);
      observer.onCompleted();
    }
  }

  /** Accepts the dedicated operator certificate only, with no other caller identity present. */
  private static final class OperatorOnly implements ServerInterceptor {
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
  private static boolean exactOperator(X509Certificate leaf) {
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
