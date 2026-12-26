package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import io.grpc.Server;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import org.junit.jupiter.api.Test;

class AccountFirstWalkServingTest {
  @Test
  void expiredHoldsAreSweptOnlyOnceTheListenersServe() throws Exception {
    var active = new AtomicBoolean();
    var starts = new LinkedBlockingQueue<UUID>();
    var server = mock(Server.class);
    var listeners = FirstWalkListeners.compose(composed -> composed.add(server));
    try (var serving =
        new AccountFirstWalkServing(
            active::get,
            listeners,
            after -> {
              starts.add(after);
              throw new IllegalStateException("a failed sweep is repeated");
            },
            Duration.ofMillis(20))) {
      assertThat(starts.poll(1200, TimeUnit.MILLISECONDS)).isNull();
      verify(server, never()).start();

      active.set(true);
      assertThat(starts.poll(10, TimeUnit.SECONDS)).isEqualTo(new UUID(0L, 0L));
      verify(server, timeout(1)).start();
      // The failed sweep left the same page for the next one.
      assertThat(starts.poll(10, TimeUnit.SECONDS)).isEqualTo(new UUID(0L, 0L));
      assertThat(serving.ready()).isTrue();
    }
  }
}
