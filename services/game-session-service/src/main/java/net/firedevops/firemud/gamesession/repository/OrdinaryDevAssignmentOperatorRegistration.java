package net.firedevops.firemud.gamesession.repository;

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
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.v1.AssignPreseededOperationRequest;
import net.firedevops.firemud.gamesession.v1.AssignPreseededOperationResponse;
import net.firedevops.firemud.gamesession.v1.OrdinaryDevAssignmentOperatorServiceGrpc;

/** One explicit installation operator-only endpoint. No workload impersonation or bearer. */
public final class OrdinaryDevAssignmentOperatorRegistration {
  private static final String URI =
      "spiffe://firemud/ns/playable-dev/sa/playable-dev-installation-operator";
  private static final int MAX_REQUEST_BYTES = 128;

  private OrdinaryDevAssignmentOperatorRegistration() {}

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory gsKeys,
      TrustManagerFactory dedicatedTrust,
      X509Certificate operatorCa,
      X509Certificate workloadCa,
      OrdinaryDevAssignmentOperatorOwner owner) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    requireDedicatedTrust(dedicatedTrust, operatorCa, workloadCa);
    var receiver = new Receiver(Objects.requireNonNull(owner));
    var factory =
        new BoundedGrpcServerFactory(
            address,
            List.of(),
            Objects.requireNonNull(gsKeys),
            dedicatedTrust,
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            MAX_REQUEST_BYTES);
    factory.addService(ServerInterceptors.interceptForward(receiver, new OperatorOnly()));
    return factory.createServer();
  }

  static void requireDedicatedTrust(
      TrustManagerFactory trust, X509Certificate operator, X509Certificate workload) {
    Objects.requireNonNull(trust);
    Objects.requireNonNull(operator);
    Objects.requireNonNull(workload);
    try {
      var subject = new X500Principal("CN=FireMUD playable-dev installation operator CA");
      boolean[] usage = operator.getKeyUsage();
      if (!subject.equals(operator.getSubjectX500Principal())
          || !subject.equals(operator.getIssuerX500Principal())
          || operator.getBasicConstraints() != 0
          || usage == null
          || usage.length <= 5
          || !usage[5]
          || MessageDigest.isEqual(operator.getEncoded(), workload.getEncoded())
          || MessageDigest.isEqual(
              operator.getPublicKey().getEncoded(), workload.getPublicKey().getEncoded())) {
        throw invalid();
      }
      operator.checkValidity();
      operator.verify(operator.getPublicKey());
      var managers = trust.getTrustManagers();
      if (managers.length != 1 || !(managers[0] instanceof X509TrustManager manager))
        throw invalid();
      var issuers = manager.getAcceptedIssuers();
      if (issuers == null
          || issuers.length != 1
          || !MessageDigest.isEqual(issuers[0].getEncoded(), operator.getEncoded()))
        throw invalid();
    } catch (GeneralSecurityException | RuntimeException denied) {
      throw invalid();
    }
  }

  static boolean exactOperator(X509Certificate leaf) {
    if (leaf == null) return false;
    try {
      var names = leaf.getSubjectAlternativeNames();
      if (names == null) return false;
      int count = 0;
      for (var name : names) {
        if (name.isEmpty() || !Integer.valueOf(6).equals(name.get(0))) continue;
        if (name.size() != 2 || !URI.equals(name.get(1))) return false;
        count++;
      }
      return count == 1;
    } catch (java.security.cert.CertificateParsingException | RuntimeException denied) {
      return false;
    }
  }

  static UUID operation(AssignPreseededOperationRequest req) {
    if (req == null
        || req.getSerializedSize() > MAX_REQUEST_BYTES
        || !req.getUnknownFields().asMap().isEmpty()
        || req.getSchemaVersionCount() != 1
        || req.getSchemaVersion(0) != 1
        || req.getOperatorOperationIdCount() != 1) throw invalid();
    String text = req.getOperatorOperationId(0);
    var id = UUID.fromString(text);
    if (id.equals(new UUID(0, 0)) || !id.toString().equals(text)) throw invalid();
    return id;
  }

  private static final class OperatorOnly implements ServerInterceptor {
    private static final Metadata.Key<String> AUTH =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      boolean allowed = false;
      try {
        var tls = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
        var certs = tls == null ? null : tls.getPeerCertificates();
        allowed =
            OrdinaryDevAssignmentOperatorServiceGrpc.getAssignPreseededOperationMethod()
                    .getFullMethodName()
                    .equals(call.getMethodDescriptor().getFullMethodName())
                && !headers.containsKey(AUTH)
                && certs != null
                && certs.length > 0
                && certs[0] instanceof X509Certificate cert
                && exactOperator(cert)
                && GrpcPeerIdentity.current() == null
                && !SessionContext.hasAuthenticatedCallerContext()
                && !SessionContext.isInternalService()
                && SessionContext.getServiceName() == null
                && SessionContext.getServiceInstanceId() == null;
      } catch (javax.net.ssl.SSLPeerUnverifiedException | RuntimeException denied) {
      }
      if (!allowed) {
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return next.startCall(call, headers);
    }
  }

  private static final class Receiver
      extends OrdinaryDevAssignmentOperatorServiceGrpc
          .OrdinaryDevAssignmentOperatorServiceImplBase {
    private final OrdinaryDevAssignmentOperatorOwner owner;

    Receiver(OrdinaryDevAssignmentOperatorOwner owner) {
      this.owner = owner;
    }

    @Override
    public void assignPreseededOperation(
        AssignPreseededOperationRequest request,
        StreamObserver<AssignPreseededOperationResponse> out) {
      final UUID operation;
      try {
        operation = operation(request);
      } catch (RuntimeException malformed) {
        out.onError(
            Status.INVALID_ARGUMENT
                .withDescription("Exact assignment operation required")
                .asRuntimeException());
        return;
      }
      try {
        var result = owner.assign(operation);
        out.onNext(
            AssignPreseededOperationResponse.newBuilder()
                .setSchemaVersion(1)
                .setOperatorOperationId(result.operationId().toString())
                .setCommittedReceipt(result.receipt().toByteString())
                .setCommittedReceiptDigest(result.receiptDigest())
                .build());
        out.onCompleted();
      } catch (RuntimeException unavailable) {
        out.onError(
            Status.UNAVAILABLE
                .withDescription("Exact ordinary assignment unavailable")
                .asRuntimeException());
      }
    }
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact dedicated ordinary assignment operator required");
  }
}
