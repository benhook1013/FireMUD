package net.firedevops.firemud.accountservice.service.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccountPlayerSignInLimitsTest {
  @Test
  void onlyAFewChecksRunAtOnceAndTheRestAreAskedToRetry() throws Exception {
    var limits = new AccountPlayerSignInLimits(() -> null, Duration.ofMillis(50));
    var running = new CountDownLatch(AccountPlayerSignInLimits.CONCURRENT_CHECKS);
    var finish = new CountDownLatch(1);
    try (var callers = Executors.newFixedThreadPool(AccountPlayerSignInLimits.CONCURRENT_CHECKS)) {
      var checks =
          IntStream.range(0, AccountPlayerSignInLimits.CONCURRENT_CHECKS)
              .<Future<String>>mapToObj(ignored ->
                  callers.submit(() ->
                      limits.signIn(
                          null,
                          Transport.HTTP,
                          "first@example.test",
                          () -> {
                            running.countDown();
                            await(finish);
                            return "signed in";
                          })))
              .toList();
      try {
        assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() ->
                limits.signIn(null, Transport.HTTP, "other@example.test", () -> "must not run"))
            .isInstanceOfSatisfying(
                AuthenticationException.class,
                refusal -> {
                  assertThat(refusal.getCode()).isEqualTo("AUTH_RETRY_LATER");
                  assertThat(refusal.getRetryAfterMillis()).isEqualTo(2_000L);
                });
        assertThatThrownBy(() -> limits.boundedAnonymousPasswordWork(() -> "must not run"))
            .isInstanceOf(AuthenticationException.class);
      } finally {
        finish.countDown();
      }
      for (var check : checks) assertThat(check.get()).isEqualTo("signed in");
    }
    assertThat(limits.boundedAnonymousPasswordWork(() -> "registered")).isEqualTo("registered");
    assertThatThrownBy(() ->
            limits.signIn(
                null,
                Transport.HTTP,
                "other@example.test",
                () -> {
                  throw new IllegalStateException("hashing failed");
                }))
        .hasMessage("hashing failed");
    var recovered = new CountDownLatch(AccountPlayerSignInLimits.CONCURRENT_CHECKS);
    var releaseRecovered = new CountDownLatch(1);
    try (var callers = Executors.newFixedThreadPool(AccountPlayerSignInLimits.CONCURRENT_CHECKS)) {
      var checks =
          IntStream.range(0, AccountPlayerSignInLimits.CONCURRENT_CHECKS)
              .<Future<String>>mapToObj(ignored ->
                  callers.submit(() ->
                      limits.signIn(
                          null,
                          Transport.HTTP,
                          "other@example.test",
                          () -> {
                            recovered.countDown();
                            await(releaseRecovered);
                            return "place returned";
                          })))
              .toList();
      try {
        assertThat(recovered.await(30, TimeUnit.SECONDS))
            .as("all check slots are available after an exception")
            .isTrue();
      } finally {
        releaseRecovered.countDown();
      }
      for (var check : checks) {
        assertThat(check.get(30, TimeUnit.SECONDS)).isEqualTo("place returned");
      }
    }
  }

  @Test
  void anonymousPasswordWorkCannotTakeBothPlacesAndReleasesItsLimitOnFailure() throws Exception {
    var limits = new AccountPlayerSignInLimits(() -> null, Duration.ofMillis(50));
    var running = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var callers = Executors.newSingleThreadExecutor()) {
      Future<String> registration =
          callers.submit(() ->
              limits.boundedAnonymousPasswordWork(() -> {
                running.countDown();
                await(release);
                return "registered";
              }));
      try {
        assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> limits.boundedAnonymousPasswordWork(() -> "must not run"))
            .isInstanceOfSatisfying(
                AuthenticationException.class,
                refusal -> {
                  assertThat(refusal.getCode()).isEqualTo("AUTH_RETRY_LATER");
                  assertThat(refusal.getRetryAfterMillis()).isEqualTo(2_000L);
                });
        assertThat(limits.signIn(null, Transport.HTTP, "player@example.test", () -> "signed in"))
            .isEqualTo("signed in");
        assertThatThrownBy(() -> limits.boundedAnonymousPasswordWork(() -> "reset must not run"))
            .isInstanceOf(AuthenticationException.class);
      } finally {
        release.countDown();
      }
      assertThat(registration.get(30, TimeUnit.SECONDS)).isEqualTo("registered");
    }

    assertThatThrownBy(() ->
            limits.boundedAnonymousPasswordWork(() -> {
              throw new IllegalStateException("registration failed");
            }))
        .hasMessage("registration failed");
    assertThat(limits.boundedAnonymousPasswordWork(() -> "place returned"))
        .isEqualTo("place returned");
  }

  @Test
  void concurrencyOnlyAdmitsAnExistingUsernameWithAnInternalTab() {
    String username = "tab\tname";
    assertThat(
            AccountPlayerSignInLimits.concurrencyOnly()
                .signIn(null, Transport.HTTP, username, () -> username))
        .isEqualTo(username);
  }

  @Test
  void aWaitingCheckNeverHoldsADatabaseTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() ->
              AccountPlayerSignInLimits.concurrencyOnly()
                  .signIn(null, Transport.HTTP, "first@example.test", () -> "must not run"))
          .isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.clear();
    }
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "none",
      value = {
        "203.0.113.7, 203.0.113.7",
        "::ffff:203.0.113.7, 203.0.113.7",
        "2001:db8:1:2:3:4:5:6, 2001:db8:1:2:0:0:0:0",
        "none, none",
        "not-an-address, none",
        "0.0.0.0, none",
        "127.0.0.1, none",
        "::1, none",
        "10.42.0.1, none",
        "172.16.0.1, none",
        "192.168.1.1, none",
        "169.254.1.1, none",
        "100.64.0.1, none",
        "fd00::1, none",
        "fe80::1, none"
      })
  void onlyAPublicAddressStandsForOneClient(String literal, String individual) {
    assertThat(AccountPlayerSignInLimits.individualAddress(literal)).isEqualTo(individual);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
