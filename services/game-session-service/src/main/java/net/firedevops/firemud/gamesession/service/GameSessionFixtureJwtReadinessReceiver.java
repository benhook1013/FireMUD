package net.firedevops.firemud.gamesession.service;

import io.grpc.BindableService;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.gamesession.config.GameSessionJwtReadinessProbeOwnerWorkloadGuard;
import net.firedevops.firemud.gamesession.service.impl.GameSessionJwtReadinessReceiverGrpcService;
import org.springframework.boot.ssl.SslBundles;

/** Explicit isolated-fixture registration; no scanning or automatic runtime activation. */
public final class GameSessionFixtureJwtReadinessReceiver {
  private GameSessionFixtureJwtReadinessReceiver() {}

  public static BindableService explicitRegistration(
      PreV1GateWaivers fixture,
      String namespace,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      SslBundles sslBundles,
      int maxControlUiTenantScopes) {
    if (!Objects.requireNonNull(fixture).enabled()) {
      throw new IllegalStateException("Explicit pre-v1 receiver fixture is required");
    }
    var clock = Clock.systemUTC();
    var owner = new GameSessionJwtReadinessProbeOwnerClient(endpoints, tls, channels, namespace);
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
            maxControlUiTenantScopes);
    var engine =
        new GameSessionJwtReadinessReceiverEngine(
            new GameSessionJwtReadinessProbeOwnerWorkloadGuard(namespace),
            identity,
            owner,
            new GameSessionJwtReadinessReceiverProtoMapper(),
            crypto,
            clock);
    return () -> GameSessionJwtReadinessReceiverGrpcService.authenticatedService(engine);
  }
}
