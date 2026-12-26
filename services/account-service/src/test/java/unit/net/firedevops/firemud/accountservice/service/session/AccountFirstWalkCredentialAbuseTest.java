package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.RedisURI;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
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
    // The callers close last, because one of them accepts until the server socket closes.
    try (var callers = Executors.newFixedThreadPool(5);
        var silent = new ServerSocket(0, 50, InetAddress.ofLiteral("127.0.0.1"));
        var limits =
            new AccountFirstWalkCredentialAbuse(
                new LettuceAccountCoordinationPinnedConnectionProvider(
                    RedisURI.builder()
                        .withHost("127.0.0.1")
                        .withPort(silent.getLocalPort())
                        .withTimeout(Duration.ofSeconds(60))
                        .build()),
                new byte[32],
                Clock.systemUTC())) {
      var connections = new CopyOnWriteArrayList<Socket>();
      var accepting =
          callers.submit(() -> {
            while (true) connections.add(silent.accept());
          });
      var service = limits.service();
      var source = new CredentialSourceContext("192.0.2.7", Transport.HTTP);
      var signIns = new ArrayList<Callable<Decision>>();
      var together = new CyclicBarrier(4);
      for (int i = 0; i < 4; i++) {
        signIns.add(() -> {
          together.await();
          return service.admit(source, "first@example.test");
        });
      }

      long started = System.nanoTime();
      for (var signIn : callers.invokeAll(signIns)) {
        assertThat(signIn.get().outcome()).isEqualTo(Outcome.UNAVAILABLE);
      }
      assertThat(accepting).isNotDone();
      assertThat(connections).hasSize(1);
      // One after another they would need four decision times.
      assertThat(Duration.ofNanos(System.nanoTime() - started))
          .isLessThan(AccountFirstWalkCredentialAbuse.POLICY.decisionTimeout().multipliedBy(3));
    }
  }
}
