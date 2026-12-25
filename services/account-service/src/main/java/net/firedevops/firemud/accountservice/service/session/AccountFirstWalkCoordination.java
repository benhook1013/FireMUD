package net.firedevops.firemud.accountservice.service.session;

import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import java.time.Duration;
import java.util.Arrays;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseRedisScriptContribution;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;

/** Account's own Redis connections from its mounted ACL users and Redis CAs; no other URI. */
final class AccountFirstWalkCoordination {
  private static final String COORDINATION = "redis-coord.playable-dev.svc.cluster.local";
  private static final String CACHE = "redis-cache.playable-dev.svc.cluster.local";
  private static final int PORT = 6380;
  private static final Duration TIMEOUT = Duration.ofSeconds(2);

  private AccountFirstWalkCoordination() {}

  static LettuceAccountCoordinationPinnedConnectionProvider open(FirstWalkWorkload workload) {
    return open(
        workload,
        COORDINATION,
        "account-coordination",
        AccountGameplayDelegationRedisClient.REQUIRED_ACL_IDENTITY);
  }

  /** The sign-in limits live on the cache instance, under their own ACL user. */
  static LettuceAccountCoordinationPinnedConnectionProvider openCache(FirstWalkWorkload workload) {
    return open(
        workload,
        CACHE,
        "account-abuse-cache",
        AccountCredentialAbuseRedisScriptContribution.PRINCIPAL);
  }

  private static LettuceAccountCoordinationPinnedConnectionProvider open(
      FirstWalkWorkload workload, String host, String mount, String user) {
    var password = workload.password(mount, user);
    try {
      var credentials = RedisCredentials.just(user, password);
      var uri =
          RedisURI.Builder.redis(host, PORT)
              .withSsl(true)
              .withVerifyPeer(true)
              .withDatabase(0)
              .withTimeout(TIMEOUT)
              .withAuthentication(RedisCredentialsProvider.from(() -> credentials))
              .build();
      return new LettuceAccountCoordinationPinnedConnectionProvider(
          uri, SslOptions.builder().trustManager(workload.path(mount, "ca.crt").toFile()).build());
    } finally {
      Arrays.fill(password, '\0');
    }
  }
}
