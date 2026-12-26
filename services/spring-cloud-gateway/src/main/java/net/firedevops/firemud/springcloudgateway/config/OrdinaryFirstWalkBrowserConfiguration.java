package net.firedevops.firemud.springcloudgateway.config;

import io.grpc.ManagedChannel;
import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.security.AccountPublicJwksReadClient;
import net.firedevops.firemud.common.security.GatewayConnectContextKeys;
import net.firedevops.firemud.common.security.MountedAccountPublicJwksSource;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenAdmissionMonitor;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOperatorRegistration;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission;
import net.firedevops.firemud.springcloudgateway.connecttoken.GatewayCoordinationConnections;
import net.firedevops.firemud.springcloudgateway.filter.BrowserSignInFilter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.filter.factory.RequestRateLimiterGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Opens the public browser WebSocket for the playable-dev walk, by single-use connect token only
 * (ADR 0029). Telnet does not depend on any of it. Default off, with its own second switch.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = {FirstWalkWorkload.ENABLED, OrdinaryFirstWalkBrowserConfiguration.ENABLED},
    havingValue = "true")
class OrdinaryFirstWalkBrowserConfiguration {
  static final String ENABLED = "firemud.first-walk.browser.enabled";
  private static final String GATEWAY = "firemud.gateway.";
  private static final String COORDINATION = "redis-coord.playable-dev.svc.cluster.local";
  private static final int COORDINATION_PORT = 6380;
  private static final String COORDINATION_MOUNT = "gateway-coordination";
  private static final int MAX_KEY_BYTES = 16 * 1024;

  /** The same two-node Coordination Redis, and so the same bar, as Account's. */
  private static final int REQUIRED_REPLICAS = 1;

  @Bean(destroyMethod = "close")
  GatewayCoordinationConnections gatewayCoordinationConnections(
      FirstWalkWorkload workload, Environment environment) {
    var user = GatewayConnectTokenReplayContract.PRINCIPAL;
    var password = workload.password(COORDINATION_MOUNT, user);
    try {
      var credentials = RedisCredentials.just(user, password);
      var uri =
          RedisURI.Builder.redis(COORDINATION, COORDINATION_PORT)
              .withSsl(true)
              .withVerifyPeer(true)
              .withDatabase(0)
              // Longer than WAITAOF itself may wait, so its own answer always arrives first.
              .withTimeout(
                  Duration.ofSeconds(2).plusMillis(acknowledgementTimeoutMillis(environment)))
              .withAuthentication(RedisCredentialsProvider.from(() -> credentials))
              .build();
      return new GatewayCoordinationConnections(
          uri,
          SslOptions.builder()
              .trustManager(workload.path(COORDINATION_MOUNT, "ca.crt").toFile())
              .build());
    } finally {
      Arrays.fill(password, '\0');
    }
  }

  @Bean
  ConnectTokenReplayOwner connectTokenReplayOwner(
      GatewayCoordinationConnections connections, Environment environment, MeterRegistry metrics) {
    return new ConnectTokenReplayOwner(
        connections,
        new ConnectTokenReplayOwner.Settings(
            environment.getProperty(GATEWAY + "replay-domain"),
            clockSkewMillis(environment),
            REQUIRED_REPLICAS,
            acknowledgementTimeoutMillis(environment)),
        metrics);
  }

  @Bean(destroyMethod = "shutdownNow")
  ManagedChannel browserSignInChannel(
      ServiceEndpointsProperties endpoints, FirstWalkWorkload workload, GrpcChannelFactory channels)
      throws IOException {
    String target = endpoints.getAccountService();
    if (target == null || target.isBlank())
      throw FirstWalkWorkload.refused("missing Account endpoint");
    return channels.buildChannelWithoutRetries(target, 6565, workload.tls(), true);
  }

  @Bean
  BrowserSignInFilter browserSignInFilter(
      @Qualifier("browserSignInChannel") ManagedChannel channel,
      RequestRateLimiterGatewayFilterFactory rateLimits,
      @Qualifier("gatewayClientIpKeyResolver") KeyResolver clientIp) {
    var config = new RequestRateLimiterGatewayFilterFactory.Config().setKeyResolver(clientIp);
    return new BrowserSignInFilter(channel, rateLimits.apply(config));
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  ConnectTokenAdmissionMonitor connectTokenAdmissionMonitor(
      ServiceEndpointsProperties endpoints,
      FirstWalkWorkload workload,
      GrpcChannelFactory channels,
      ConnectTokenReplayOwner replay,
      MeterRegistry metrics) {
    var account =
        new AccountPublicJwksReadClient(
            endpoints, workload.tls(), channels, FirstWalkWorkload.NAMESPACE);
    return new ConnectTokenAdmissionMonitor(
        new MountedAccountPublicJwksSource(account, FirstWalkWorkload.NAMESPACE),
        replay,
        metrics,
        Clock.systemUTC());
  }

  @Bean
  FirstPartyConnectAdmission firstPartyConnectAdmission(
      FirstWalkWorkload workload,
      ConnectTokenAdmissionMonitor monitor,
      ConnectTokenReplayOwner replay,
      Environment environment) {
    return new FirstPartyConnectAdmission(
        Set.of(workload.setting("browser.origins").split(",", -1)),
        monitor::accountKey,
        replay,
        GatewayConnectContextKeys.signingKey(
            workload.file("connect-context-signing", "private.pem", MAX_KEY_BYTES)),
        clockSkewMillis(environment),
        Clock.systemUTC());
  }

  @Bean(destroyMethod = "close")
  FirstWalkListeners firstWalkBrowserOperatorListener(
      FirstWalkWorkload workload, ConnectTokenReplayOwner replay) throws IOException {
    return FirstWalkListeners.start(listeners ->
        listeners.add(
            ConnectTokenReplayOperatorRegistration.createUnstarted(
                FirstWalkWorkload.NAMESPACE,
                FirstWalkWorkload.operatorAddress(FirstWalkPorts.GATEWAY_OPERATOR),
                workload.keys(),
                workload.operatorTrust(),
                replay)));
  }

  private static int acknowledgementTimeoutMillis(Environment environment) {
    return environment.getProperty(GATEWAY + "replay-consume-ack-timeout-ms", Integer.class, 1_000);
  }

  private static int clockSkewMillis(Environment environment) {
    return environment.getProperty(GATEWAY + "connect-token-clock-skew-ms", Integer.class, 5_000);
  }
}
