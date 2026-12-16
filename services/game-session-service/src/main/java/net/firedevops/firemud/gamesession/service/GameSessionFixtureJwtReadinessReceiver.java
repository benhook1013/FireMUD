package net.firedevops.firemud.gamesession.service;

import io.grpc.BindableService;
import io.grpc.ServerInterceptors;
import java.time.Clock;
import java.time.Duration;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.gamesession.config.GameSessionJwtReadinessProbeOwnerWorkloadGuard;
import net.firedevops.firemud.gamesession.service.impl.GameSessionJwtReadinessReceiverGrpcService;
import org.springframework.boot.ssl.SslBundles;

/** Explicit composition of the installed Game Session readiness probe receiver. */
public final class GameSessionFixtureJwtReadinessReceiver {
  private GameSessionFixtureJwtReadinessReceiver() {}

  public static BindableService explicitRegistration(
      String namespace,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      SslBundles sslBundles,
      Runnable requireCurrentFixture) {
    var clock = Clock.systemUTC();
    var owner =
        new GameSessionJwtReadinessProbeOwnerClient(endpoints, tls, channels, namespace, true);
    var identity =
        new GameSessionJwtReadinessProtectedLocalIdentityProvider(owner, sslBundles, namespace);
    var source = new GameSessionJwtReadinessProtectedJwksSource(identity);
    var crypto =
        new GameSessionJwtReadinessProbeCrypto(
            expectedSource ->
                new AccountAsymmetricJwtVerifier(
                    new AccountPublicJwksCache(
                        source, expectedSource, clock, Duration.ofSeconds(5)),
                    clock),
            1);
    var engine =
        new GameSessionJwtReadinessReceiverEngine(
            new GameSessionJwtReadinessProbeOwnerWorkloadGuard(namespace),
            identity,
            owner,
            new GameSessionJwtReadinessReceiverProtoMapper(),
            crypto,
            clock);
    var receiver = new GameSessionJwtReadinessReceiverGrpcService(engine, requireCurrentFixture);
    return () -> ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor());
  }
}
