package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.RedisURI;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.CredentialSourceContext;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Decision;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Outcome;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import org.junit.jupiter.api.Test;

class AccountFirstWalkCredentialAbuseTest {
  @Test
  void simultaneousSignInsShareOneAttemptToReachASilentCache() throws Exception {
    // Accepts the connection but never answers, for much longer than a sign-in may wait.
    try (var silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var limits =
            new AccountFirstWalkCredentialAbuse(
                new LettuceAccountCoordinationPinnedConnectionProvider(
                    RedisURI.builder()
                        .withHost("127.0.0.1")
                        .withPort(silent.getLocalPort())
                        .withTimeout(Duration.ofSeconds(60))
                        .build()),
                new byte[32],
                Clock.systemUTC());
        var callers = Executors.newFixedThreadPool(4)) {
      var service = limits.service();
      var source = new CredentialSourceContext("192.0.2.7", Transport.HTTP);
      var signIns = new ArrayList<Callable<Decision>>();
      for (int i = 0; i < 4; i++) signIns.add(() -> service.admit(source, "first@example.test"));

      long started = System.nanoTime();
      for (var signIn : callers.invokeAll(signIns)) {
        assertThat(signIn.get().outcome()).isEqualTo(Outcome.UNAVAILABLE);
      }
      // One after another they would need four decision times.
      assertThat(Duration.ofNanos(System.nanoTime() - started))
          .isLessThan(AccountFirstWalkCredentialAbuse.POLICY.decisionTimeout().multipliedBy(3));
    }
  }
}
