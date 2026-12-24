package net.firedevops.firemud.accountservice.service.session;

import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import java.nio.charset.StandardCharsets;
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
    var user = new String(workload.file(MOUNT, "username", 128), StandardCharsets.US_ASCII);
    if (!AccountGameplayDelegationRedisClient.REQUIRED_ACL_IDENTITY.equals(user)) {
      throw FirstWalkWorkload.refused(MOUNT + "/username is not Account's Coordination user");
    }
    var raw = workload.file(MOUNT, "password", 4096);
    var password = new char[raw.length];
    try {
      for (int i = 0; i < raw.length; i++) {
        if (raw[i] < 33 || raw[i] > 126) {
          throw FirstWalkWorkload.refused(MOUNT + "/password must be printable ASCII");
        }
        password[i] = (char) raw[i];
      }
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
      Arrays.fill(raw, (byte) 0);
      Arrays.fill(password, '\0');
    }
  }
}
