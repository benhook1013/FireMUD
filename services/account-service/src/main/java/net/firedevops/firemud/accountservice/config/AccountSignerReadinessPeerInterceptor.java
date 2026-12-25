package net.firedevops.firemud.accountservice.config;

import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.firedevops.firemud.account.v1.AccountFixtureJwtReadinessReceiverServiceGrpc;
import net.firedevops.firemud.account.v1.AccountJwtReadinessProbeOwnerServiceGrpc;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource.InventoryUnavailableException;

/** Admits the signer-readiness methods only from the exact current listener peers. */
final class AccountSignerReadinessPeerInterceptor implements ServerInterceptor {
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private static final Map<String, String> PEERS =
      Map.of(
          AccountFixtureJwtReadinessReceiverServiceGrpc.getReceiveOwnPodReadinessProbeMethod()
              .getFullMethodName(),
          "account-service",
          AccountJwtReadinessProbeOwnerServiceGrpc.getGetCurrentReadinessProbeOwnerMethod()
              .getFullMethodName(),
          "game-session-service",
          AccountJwtReadinessProbeOwnerServiceGrpc.getGetCurrentReadinessReceiverMetadataMethod()
              .getFullMethodName(),
          "game-session-service");

  private final AccountInstalledFixtureReadiness readiness;

  AccountSignerReadinessPeerInterceptor(AccountInstalledFixtureReadiness readiness) {
    this.readiness = readiness;
  }

  static boolean protects(String fullMethodName) {
    return AccountInstalledFixtureReadiness.DELIVERY_METHOD.equals(fullMethodName)
        || PEERS.containsKey(fullMethodName);
  }

  static Set<String> protectedMethods() {
    var methods = new HashSet<>(PEERS.keySet());
    methods.add(AccountInstalledFixtureReadiness.DELIVERY_METHOD);
    return Set.copyOf(methods);
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    String method = call.getMethodDescriptor().getFullMethodName();
    if (AccountInstalledFixtureReadiness.DELIVERY_METHOD.equals(method)) {
      if (!headers.containsKey(AUTHORIZATION)) {
        // This method has its own listener-port and exact harness URI/SPKI interceptor.
        return next.startCall(call, headers);
      }
      call.close(Status.PERMISSION_DENIED, new Metadata());
      return new ServerCall.Listener<>() {};
    }
    String service = PEERS.get(method);
    if (service == null) {
      return next.startCall(call, headers);
    }
    try {
      if (!headers.containsKey(AUTHORIZATION)
          && call.getAttributes().get(Grpc.TRANSPORT_ATTR_LOCAL_ADDR)
              instanceof InetSocketAddress listener) {
        var tls = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
        if (tls != null) {
          var peer = AccountJwtReadinessTrustBinding.identifyPeer(tls.getPeerCertificates());
          try {
            readiness.requireReceiverPeer(service, listener.getPort(), peer);
          } catch (InventoryUnavailableException unavailable) {
            call.close(
                Status.UNAVAILABLE.withDescription("Fixture validator inventory unavailable"),
                new Metadata());
            return new ServerCall.Listener<>() {};
          } catch (RuntimeException failure) {
            if (AccountInstalledFixtureReadiness.isStorageUnavailable(failure)) {
              call.close(
                  Status.UNAVAILABLE.withDescription("Fixture owner storage unavailable"),
                  new Metadata());
              return new ServerCall.Listener<>() {};
            }
            throw failure;
          }
          return next.startCall(call, headers);
        }
      }
    } catch (IOException | RuntimeException refused) {
      // The listener, TLS peer and installed validator inventory must all be current.
    }
    call.close(Status.PERMISSION_DENIED, new Metadata());
    return new ServerCall.Listener<>() {};
  }
}
