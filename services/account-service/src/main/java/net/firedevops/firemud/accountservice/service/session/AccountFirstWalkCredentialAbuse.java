package net.firedevops.firemud.accountservice.service.session;

import io.lettuce.core.api.StatefulRedisConnection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Generation;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy.Rule;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy.Signals;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicySource;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseRedisStore;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Backend;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Buckets;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseSettlement;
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
   * them for a name that has five, start a wait there. Other addresses can still use that name, so
   * nobody can keep its owner out.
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
    var cache = new Cache();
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

  /** The operator's store limits; the admission cap is out of a stranger's reach. */
  private static AccountCredentialAbusePolicy players(String scope, List<Rule> rules) {
    return new AccountCredentialAbusePolicy(
        scope,
        POLICY.validFrom(),
        POLICY.validUntil(),
        POLICY.window(),
        POLICY.timeToLive(),
        POLICY.maximumLiveWindows(),
        POLICY.maximumActiveSubjects(),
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

  /** Connects on first use, because Account starts before anyone can sign in. */
  private final class Cache implements Backend {
    private CompletableFuture<AccountCredentialAbuseRedisStore> opening;

    /** One shared attempt; each caller waits for its own decision time only, then is refused. */
    private AccountCredentialAbuseRedisStore store(long waitMillis) {
      try {
        return opening().get(waitMillis, TimeUnit.MILLISECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw unavailable(interrupted);
      } catch (ExecutionException | TimeoutException notConnected) {
        throw unavailable(notConnected);
      }
    }

    private synchronized CompletableFuture<AccountCredentialAbuseRedisStore> opening() {
      if (opening == null || opening.isCompletedExceptionally()) {
        opening =
            open()
                .thenApply(connection ->
                    AccountCredentialAbuseRedisStore.recovering(connection, this::open));
      }
      return opening;
    }

    private CompletableFuture<StatefulRedisConnection<byte[], byte[]>> open() {
      return CompletableFuture.supplyAsync(connections::openPinnedConnection);
    }

    private static IllegalStateException unavailable(Exception cause) {
      return new IllegalStateException("The sign-in limits' cache is unavailable", cause);
    }

    @Override
    public Signals admit(AccountCredentialAbusePolicy policy, Buckets buckets, Instant now) {
      return store(policy.decisionTimeout().toMillis()).admit(policy, buckets, now);
    }

    @Override
    public boolean recordFailure(
        AccountCredentialAbusePolicy policy, Buckets buckets, Instant now) {
      return store(policy.decisionTimeout().toMillis()).recordFailure(policy, buckets, now);
    }

    @Override
    public boolean settleRetainedFailure(AccountCredentialAbuseSettlement facts, Instant now) {
      return store(facts.decisionTimeoutMillis()).settleRetainedFailure(facts, now);
    }

    @Override
    public OptionalLong observeRetainedWindow(AccountCredentialAbuseSettlement facts, Instant now) {
      return store(facts.decisionTimeoutMillis()).observeRetainedWindow(facts, now);
    }
  }
}
