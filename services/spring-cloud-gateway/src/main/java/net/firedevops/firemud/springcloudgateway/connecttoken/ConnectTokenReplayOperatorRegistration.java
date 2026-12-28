package net.firedevops.firemud.springcloudgateway.connecttoken;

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
import java.util.function.Supplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.Readiness;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.State;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gateway.v1.ConnectTokenReplayOperatorServiceGrpc;
import net.firedevops.firemud.gateway.v1.ReadReplayAdmissionRequest;
import net.firedevops.firemud.gateway.v1.ReopenReplayAdmissionRequest;
import net.firedevops.firemud.gateway.v1.ReplayAdmission;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner.ReopenRefusedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The install tool's own loopback listener for opening browser admission after a quarantine. Only
 * the dedicated operator certificate is accepted, and Gateway still proves the quarantine itself.
 */
public final class ConnectTokenReplayOperatorRegistration {
  static final String OPERATOR_URI =
      "spiffe://firemud/ns/playable-dev/sa/playable-dev-installation-operator";
  private static final int MAX_REQUEST_BYTES = 256;
  private static final Logger LOG =
      LoggerFactory.getLogger(ConnectTokenReplayOperatorRegistration.class);
  private static final Context.Key<Boolean> VERIFIED =
      Context.key("connect-token-replay-operator-verified-tls");
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  private ConnectTokenReplayOperatorRegistration() {}

  /** {@code operatorOnlyTrust} must hold only the operator CA. The caller starts and stops it. */
  public static Server createUnstarted(
      String namespace,
      String loopbackAddress,
      KeyManagerFactory gatewayServerKeys,
      TrustManagerFactory operatorOnlyTrust,
      ConnectTokenReplayOwner owner) {
    Objects.requireNonNull(owner, "owner");
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        true, namespace, loopbackAddress);
    if (!loopbackAddress.startsWith("127.0.0.1:")) {
      throw new IllegalArgumentException("Replay operator listener must be loopback");
    }
    var factory =
        new BoundedGrpcServerFactory(
            loopbackAddress,
            List.of(),
            Objects.requireNonNull(gatewayServerKeys, "gatewayServerKeys"),
            Objects.requireNonNull(operatorOnlyTrust, "operatorOnlyTrust"),
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            MAX_REQUEST_BYTES);
    factory.addService(
        ServerInterceptors.interceptForward(new OperatorService(owner), new OperatorOnly()));
    return factory.createServer();
  }

  private static final class OperatorService
      extends ConnectTokenReplayOperatorServiceGrpc.ConnectTokenReplayOperatorServiceImplBase {
    private final ConnectTokenReplayOwner owner;

    OperatorService(ConnectTokenReplayOwner owner) {
      this.owner = owner;
    }

    @Override
    public void readReplayAdmission(
        ReadReplayAdmissionRequest request, StreamObserver<ReplayAdmission> observer) {
      answer(
          observer,
          request.getSchemaVersion() == 1 && request.getUnknownFields().asMap().isEmpty(),
          owner::observe);
    }

    @Override
    public void reopenReplayAdmission(
        ReopenReplayAdmissionRequest request, StreamObserver<ReplayAdmission> observer) {
      UUID operation = operation(request.getOperatorOperationId());
      answer(
          observer,
          request.getSchemaVersion() == 1
              && request.getUnknownFields().asMap().isEmpty()
              && operation != null
              && request.getExpectedFence() > 0L,
          () -> owner.reopen(request.getExpectedFence(), operation));
    }

    private static void answer(
        StreamObserver<ReplayAdmission> observer, boolean exact, Supplier<Readiness> action) {
      if (!Boolean.TRUE.equals(VERIFIED.get())) {
        observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
        return;
      }
      if (!exact) {
        observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        return;
      }
      final Readiness readiness;
      try {
        readiness = action.get();
      } catch (ReopenRefusedException refused) {
        observer.onError(
            Status.FAILED_PRECONDITION.withDescription(refused.getMessage()).asRuntimeException());
        return;
      } catch (RuntimeException unavailable) {
        LOG.warn("Replay operator request did not finish: {}", unavailable.getMessage());
        observer.onError(Status.UNAVAILABLE.asRuntimeException());
        return;
      }
      observer.onNext(
          ReplayAdmission.newBuilder()
              .setSchemaVersion(1)
              .setOpen(readiness.state() == State.OPEN)
              .setFence(readiness.replayAdmissionFence())
              .setQuarantineUntilEpochMillis(readiness.quarantineUntilMillis())
              .build());
      observer.onCompleted();
    }

    private static UUID operation(String text) {
      try {
        UUID value = UUID.fromString(text);
        return value.toString().equals(text) && !value.equals(new UUID(0L, 0L)) ? value : null;
      } catch (IllegalArgumentException malformed) {
        return null;
      }
    }
  }

  private static final class OperatorOnly implements ServerInterceptor {
    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
      SSLSession session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
      if (headers.containsKey(AUTHORIZATION) || !exactOperator(session)) {
        call.close(
            Status.PERMISSION_DENIED.withDescription("Exact dedicated operator mTLS required"),
            new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return Contexts.interceptCall(
          Context.current().withValue(VERIFIED, Boolean.TRUE), call, headers, next);
    }
  }

  /**
   * Exactly one URI name, and it is the operator's. The operator is a person's tool, not a FireMUD
   * service, so the shared service identity does not know it.
   */
  private static boolean exactOperator(SSLSession session) {
    if (session == null) return false;
    try {
      var peer = session.getPeerCertificates();
      if (peer == null || peer.length == 0 || !(peer[0] instanceof X509Certificate leaf)) {
        return false;
      }
      var names = leaf.getSubjectAlternativeNames();
      if (names == null) return false;
      var uris = names.stream().filter(name -> Integer.valueOf(6).equals(name.get(0))).toList();
      return uris.size() == 1 && OPERATOR_URI.equals(uris.get(0).get(1));
    } catch (SSLPeerUnverifiedException | CertificateParsingException unverified) {
      return false;
    }
  }
}
