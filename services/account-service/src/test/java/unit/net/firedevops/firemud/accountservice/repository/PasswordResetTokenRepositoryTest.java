package net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import net.firedevops.firemud.accountservice.repository.PasswordResetTokenRepository.PasswordWork;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;

class PasswordResetTokenRepositoryTest {
  @Test
  void timedOutLookupsHoldTheirPlacesUntilTheDatabaseWorkReallyStops() throws Exception {
    var dsl = mock(DSLContext.class);
    var repository = new PasswordResetTokenRepository(dsl);
    var entered = new CountDownLatch(4);
    var release = new CompletableFuture<Void>();
    when(dsl.connectionResult(any()))
        .thenAnswer(call -> {
          entered.countDown();
          release.join(); // Simulate a driver which ignores interruption.
          return PasswordWork.HASH;
        });

    try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      var reads =
          IntStream.range(0, 4)
              .mapToObj(i -> callers.submit(() -> repository.passwordWork("token", "a".repeat(64))))
              .toList();
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        // A fifth lookup must refuse immediately, even before the other callers time out.
        var refused = callers.submit(() -> repository.passwordWork("token", "a".repeat(64)));
        assertThat(refused.get(500, TimeUnit.MILLISECONDS)).isEqualTo(PasswordWork.UNAVAILABLE);
        for (var read : reads) {
          assertThat(read.get(2, TimeUnit.SECONDS)).isEqualTo(PasswordWork.UNAVAILABLE);
        }
        assertThat(repository.passwordWork("token", "a".repeat(64)))
            .isEqualTo(PasswordWork.UNAVAILABLE);
        verify(dsl, times(4)).connectionResult(any());
      } finally {
        release.complete(null);
      }
      await()
          .atMost(2, TimeUnit.SECONDS)
          .until(() -> repository.passwordWork("token", "a".repeat(64)) == PasswordWork.HASH);
    }
  }
}
