package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.TlsServerCredentials;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.account.v1.TenantCreationCurrentAuthorizationReadServiceGrpc;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.service.impl.TenantCreationCurrentAuthorizationReadGrpcService;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.tenant.CurrentTenantCreationAuthorizationGrpcCodec;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Explicit isolated tenant-current owner read. No creation, new holder, listener start or bearer.
 */
public final class AccountDevTenantAuthorizationManualFactory {
  private static final String NS = "playable-dev";

  private AccountDevTenantAuthorizationManualFactory() {}

  static Server openUnstarted(
      boolean enabled,
      String namespace,
      String privateAddress,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      DSLContext dsl,
      AccountTenantCreationIntentRepository intents,
      AccountTenantCreationAdmissionRepository admissions,
      AccountTenantCreationSourceOrderRepository orders,
      AccountControlUiIssuanceRepository issuances,
      AccountControlUiActorService actors,
      AccountTenantCreationOwnerSourceCapture capture,
      AccountRecentReauthenticationRepository reauthentication,
      AccountHostedTermsService terms,
      PlatformTransactionManager transactions) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        enabled, namespace, privateAddress);
    var owner =
        new AccountTenantCreationCurrentAuthorizationOwner(
            dsl,
            intents,
            admissions,
            orders,
            issuances,
            actors,
            capture,
            reauthentication,
            terms,
            transactions);
    var factory =
        new BoundedGrpcServerFactory(
            privateAddress,
            List.of(),
            Objects.requireNonNull(keys),
            Objects.requireNonNull(trust),
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinaryDevAccountTenantCurrentAuthorization(),
            CurrentTenantCreationAuthorizationGrpcCodec.MAX_WIRE_BYTES);
    factory.addService(
        ServerInterceptors.interceptForward(
            new TenantCreationCurrentAuthorizationReadGrpcService(owner, NS),
            new GrpcPeerIdentityInterceptor(),
            new Guard()));
    return factory.createServer();
  }

  static final class Guard implements ServerInterceptor {
    private static final Metadata.Key<String> AUTH =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    static boolean allows(String method, String peer) {
      return TenantCreationCurrentAuthorizationReadServiceGrpc
              .getResolveCurrentTenantCreationAuthorizationMethod()
              .getFullMethodName()
              .equals(method)
          && "spiffe://firemud/ns/playable-dev/sa/game-design-service".equals(peer);
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
      var peer = GrpcPeerIdentity.current();
      if (peer == null
          || !allows(call.getMethodDescriptor().getFullMethodName(), peer.uri())
          || headers.containsKey(AUTH)
          || SessionContext.hasAuthenticatedCallerContext()
          || SessionContext.isInternalService()
          || SessionContext.getServiceName() != null
          || SessionContext.getServiceInstanceId() != null) {
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return next.startCall(call, headers);
    }
  }
}
