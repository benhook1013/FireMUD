package net.firedevops.firemud.accountservice.service.session;

import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import java.time.Duration;
import java.util.Arrays;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;

/** Account's own Coordination connection from its mounted ACL user and Redis CA; no other URI. */
final class AccountFirstWalkCoordination {
  private static final String HOST = "redis-coord.playable-dev.svc.cluster.local";
  private static final int PORT = 6380;
  private static final String MOUNT = "account-coordination";
  private static final Duration TIMEOUT = Duration.ofSeconds(2);

  private AccountFirstWalkCoordination() {}

  static LettuceAccountCoordinationPinnedConnectionProvider open(FirstWalkWorkload workload) {
    var user = AccountGameplayDelegationRedisClient.REQUIRED_ACL_IDENTITY;
    var password = workload.password(MOUNT, user);
    try {
      var credentials = RedisCredentials.just(user, password);
      var uri =
          RedisURI.Builder.redis(HOST, PORT)
              .withSsl(true)
              .withVerifyPeer(true)
              .withDatabase(0)
              .withTimeout(TIMEOUT)
              .withAuthentication(RedisCredentialsProvider.from(() -> credentials))
              .build();
      return new LettuceAccountCoordinationPinnedConnectionProvider(
          uri,
          SslOptions.builder().trustManager(workload.path(MOUNT, "ca.crt").toFile()).build());
    } finally {
      Arrays.fill(password, '\0');
    }
  }
}
