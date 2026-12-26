package net.firedevops.firemud.accountservice.service.session;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustodyGrpcCodec;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit unstarted private composition, no Spring bean or public/automatic mounting. */
final class AccountDevOperatorManualFactory {
  private AccountDevOperatorManualFactory() {}

  record Composition(AccountDevOperatorAuthority owner, Server unstartedServer) {}

  static Composition create(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      DSLContext dsl,
      AccountControlUiActorService actors,
      DraftAuthorizationFenceRepository fences,
      AccountHostedTermsService terms,
      PlatformTransactionManager manager,
      Clock clock,
      long lifetimeMillis,
      ManagedChannel gdsChannel,
      ManagedChannel entityChannel,
      ManagedChannel gameSessionChannel,
      AccountExpiredLaunchProtections expiredLaunches,
      AccountStartSessionOperatorAuthorizationService startSession) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) {
      throw new IllegalStateException("Explicit playable-dev operator policy required");
    }
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    var readback =
        new AccountDevOperatorTargetReadback(
            gdsChannel,
            entityChannel,
            gameSessionChannel,
            expiredLaunches::settleAndExcludeActivation);
    var owner =
        new AccountDevOperatorAuthority(
            enabled, namespace, dsl, actors, fences, readback, manager, clock, lifetimeMillis);
    var factory =
        new BoundedGrpcServerFactory(
            Objects.requireNonNull(address),
            List.of(),
            Objects.requireNonNull(keys),
            Objects.requireNonNull(trust),
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.devOperatorCustody(),
            DevOperatorCustodyGrpcCodec.MAX_WIRE_BYTES);
    factory.addService(
        ServerInterceptors.interceptForward(
            new AccountDevOperatorCustodyGrpcService(owner, terms),
            new GrpcPeerIdentityInterceptor(),
            new AccountDevOperatorCustodyGrpcService.WorkloadGuard()));
    factory.addService(
        ServerInterceptors.interceptForward(
            new AccountFirstWalkLaunchAuthorizationGrpcService(owner, startSession, terms),
            new GrpcPeerIdentityInterceptor(),
            new AccountDevOperatorCustodyGrpcService.WorkloadGuard()));
    return new Composition(owner, factory.createServer());
  }
}
