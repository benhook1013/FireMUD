package net.firedevops.firemud.accountservice.service.session;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Generation;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy.Rule;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicySource;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseRedisStore;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Backend;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseSubjectKeys.DigestKey;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sign-in limits for the few people who may use playable-dev, on its shared cache Redis. Without
 * that Redis every sign-in is refused; Account itself still starts.
 */
final class AccountFirstWalkCredentialAbuse implements AutoCloseable {
  /** Five wrong passwords for one name, or twenty from one address, start a wait. */
  static final AccountCredentialAbusePolicy POLICY =
      new AccountCredentialAbusePolicy(
          "playable-dev-first-walk",
          Instant.EPOCH,
          Instant.parse("2100-01-01T00:00:00Z"),
          Duration.ofMinutes(15),
          Duration.ofMinutes(30),
          2,
          16_384,
          64L * 1024 * 1024,
          4096,
          1000,
          10_000,
          Duration.ofSeconds(2),
          Duration.ofSeconds(5),
          Duration.ofMinutes(5),
          Duration.ofSeconds(5),
          List.of(
              new Rule(20, 0, 0, Duration.ofSeconds(30)),
              new Rule(0, 5, 0, Duration.ofMinutes(1)),
              new Rule(0, 3, 200, Duration.ofMinutes(5))));

  /**
   * For players known by their own address. Twenty wrong passwords from one address, or five of
   * them for a name that has five, start a wait there. Failures for a name from other addresses
   * cannot deny a fresh address by themselves, but can combine with failures already at that
   * address to start a wait.
   */
  static final AccountCredentialAbusePolicy PLAYERS =
      players(
          "playable-dev-players",
          List.of(
              new Rule(20, 0, 0, Duration.ofSeconds(30)),
              new Rule(5, 5, 0, Duration.ofMinutes(1)),
              new Rule(3, 3, 500, Duration.ofMinutes(5))));

  /**
   * For players who all arrive from one address. Only the name can tell them apart; the total is
   * high enough that ordinary mistakes never reach it.
   */
  static final AccountCredentialAbusePolicy SHARED_ENTRY =
      players(
          "playable-dev-shared-entry",
          List.of(
              new Rule(1000, 0, 0, Duration.ofSeconds(30)),
              new Rule(5, 5, 0, Duration.ofMinutes(1)),
              new Rule(3, 3, 5000, Duration.ofMinutes(5))));

  private final LettuceAccountCoordinationPinnedConnectionProvider connections;
  private final DigestKey key;
  private final AccountCredentialAbuseService service;
  private final AccountPlayerSignInLimits.Attempts players;

  /** Takes ownership of the connections; wipes the raw key. */
  AccountFirstWalkCredentialAbuse(
      LettuceAccountCoordinationPinnedConnectionProvider connections, byte[] rawKey, Clock clock) {
    this.connections = Objects.requireNonNull(connections);
    try {
      key = new DigestKey(AccountFirstWalkMounts.keyId(rawKey), rawKey);
    } finally {
      Arrays.fill(rawKey, (byte) 0);
    }
    // Connects on first use, because Account starts before anyone can sign in.
    Backend cache =
        AccountCredentialAbuseRedisStore.connecting(
            () -> CompletableFuture.supplyAsync(connections::openPinnedConnection));
    service = service(POLICY, cache, clock);
    players =
        new AccountPlayerSignInLimits.Attempts(
            service(PLAYERS, cache, clock), service(SHARED_ENTRY, cache, clock));
  }

  private AccountCredentialAbuseService service(
      AccountCredentialAbusePolicy policy, Backend cache, Clock clock) {
    return new AccountCredentialAbuseService(
        AccountCredentialAbusePolicySource.controlled(policy, key), cache, clock);
  }

  /**
   * Players share four fifths of the database-wide subject ceiling, leaving the last fifth
   * available to operator admission. All policies still enforce the same physical memory limit;
   * the reservation is a key-count bound, not a guarantee against allocator or cache pressure.
   */
  private static AccountCredentialAbusePolicy players(String scope, List<Rule> rules) {
    return new AccountCredentialAbusePolicy(
        scope,
        POLICY.validFrom(),
        POLICY.validUntil(),
        POLICY.window(),
        POLICY.timeToLive(),
        POLICY.maximumLiveWindows(),
        POLICY.maximumActiveSubjects() * 4 / 5,
        POLICY.maximumMemoryBytes(),
        POLICY.maximumBucketMemoryBytes(),
        1_000_000,
        1_000_000,
        POLICY.decisionTimeout(),
        POLICY.maximumSignalSkew(),
        POLICY.maximumRetry(),
        POLICY.unavailableRetry(),
        rules);
  }

  /** Pins this key and policy on a new installation, and refuses a different one afterwards. */
  AccountCredentialAbuseService install(DSLContext dsl, PlatformTransactionManager transactions) {
    var pinned =
        new TransactionTemplate(transactions)
            .execute(ignored ->
                new AccountCredentialAdmissionReservationRepository(dsl)
                    .pinGeneration(
                        new Generation(POLICY.scope(), key.id(), POLICY.window().toMillis())));
    if (!Boolean.TRUE.equals(pinned)) {
      throw FirstWalkWorkload.refused(
          "account-abuse-hmac is not the key this installation started with");
    }
    return service;
  }

  AccountPlayerSignInLimits.Attempts players() {
    return players;
  }

  AccountCredentialAbuseService service() {
    return service;
  }

  @Override
  public void close() {
    try {
      connections.close();
    } finally {
      key.close();
    }
  }
}
