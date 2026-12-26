package integration.net.firedevops.firemud.springcloudgateway.connecttoken;

import static integration.net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenTestSupport.KEY_ID;
import static integration.net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenTestSupport.grantGateway;
import static integration.net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenTestSupport.redis;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.Readiness;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.State;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import net.firedevops.firemud.common.security.GatewayConnectContextKeys;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewaySigningKey;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner.ReopenRefusedException;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner.ReplayUnavailableException;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission.Refusal;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission.RefusedException;
import net.firedevops.firemud.springcloudgateway.connecttoken.GatewayCoordinationConnections;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Single use, quarantine and reopening against a real AOF primary and replica, under the exact
 * permissions the installer grants Gateway. Ordered, because one quarantine takes thirty seconds.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConnectTokenReplayRedisIntegrationTest {
  private static final String PASSWORD = "gateway-coordination-test-password";
  private static final String PRIMARY_ALIAS = "connect-token-primary";
  private static final String ORIGIN = "https://play.example.test";
  private static final Network NETWORK = Network.newNetwork();
  private static final GenericContainer<?> PRIMARY =
      redis(NETWORK).withNetworkAliases(PRIMARY_ALIAS).withExposedPorts(6379);
  private static final GenericContainer<?> REPLICA =
      redis(NETWORK, "--replicaof", PRIMARY_ALIAS, "6379").dependsOn(PRIMARY);

  private static KeyPair accountKeys;
  private static GatewaySigningKey gatewayKey;
  private static KeyPair gatewayKeys;
  private static RedisClient administrator;
  private static StatefulRedisConnection<String, String> admin;
  private static GatewayCoordinationConnections connections;
  private static ConnectTokenReplayOwner owner;
  private static FirstPartyConnectAdmission admission;
  private static Readiness open;

  @BeforeAll
  static void start() throws Exception {
    PRIMARY.start();
    REPLICA.start();
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    accountKeys = generator.generateKeyPair();
    gatewayKeys = generator.generateKeyPair();
    gatewayKey =
        new GatewaySigningKey(
            GatewayConnectContextKeys.keyId((RSAPublicKey) gatewayKeys.getPublic()),
            gatewayKeys.getPrivate());
    administrator = RedisClient.create(uri(null));
    admin = administrator.connect();
    grantGateway(admin, PASSWORD);
    connections = new GatewayCoordinationConnections(uri(PASSWORD), SslOptions.create());
    owner = owner(1);
    admission =
        new FirstPartyConnectAdmission(
            Set.of(ORIGIN),
            keyId -> KEY_ID.equals(keyId) ? (RSAPublicKey) accountKeys.getPublic() : null,
            owner,
            gatewayKey,
            0,
            Clock.systemUTC());
  }

  @AfterAll
  static void stop() {
    if (connections != null) connections.close();
    if (admin != null) admin.close();
    if (administrator != null) administrator.shutdown();
    REPLICA.stop();
    PRIMARY.stop();
    NETWORK.close();
  }

  private static RedisURI uri(String password) {
    var uri =
        RedisURI.Builder.redis(PRIMARY.getHost(), PRIMARY.getMappedPort(6379))
            .withTimeout(Duration.ofSeconds(5));
    return password == null
        ? uri.build()
        : uri.withAuthentication(GatewayConnectTokenReplayContract.PRINCIPAL, password).build();
  }

  private static ConnectTokenReplayOwner owner(int replicas) {
    return new ConnectTokenReplayOwner(
        connections,
        new ConnectTokenReplayOwner.Settings(
            GatewayConnectTokenReplayContract.REPLAY_DOMAIN, 0, replicas, 2_000),
        new SimpleMeterRegistry());
  }

  /** Every later test uses the readiness that the first one opened. */
  private static void keepOpen(Readiness opened) {
    open = opened;
  }

  @Test
  @Order(1)
  void anEmptyRedisStartsQuarantinedAndOpensOnlyWhenItsWindowHasPassed() throws Exception {
    Readiness started = owner.observe();

    assertThat(started.state()).isEqualTo(State.QUARANTINED);
    assertThat(owner.observe()).isEqualTo(started);
    assertThatThrownBy(() -> owner.reopen(started.replayAdmissionFence(), UUID.randomUUID()))
        .isInstanceOf(ReopenRefusedException.class);
    assertRefused(token(started.replayAdmissionFence(), 0), Refusal.RETRY_LATER);

    Thread.sleep(Math.max(0L, started.quarantineUntilMillis() - System.currentTimeMillis()) + 500L);
    assertThatThrownBy(() -> owner.reopen(started.replayAdmissionFence() + 1, UUID.randomUUID()))
        .isInstanceOf(ReopenRefusedException.class);
    keepOpen(owner.reopen(started.replayAdmissionFence(), UUID.randomUUID()));

    assertThat(open.state()).isEqualTo(State.OPEN);
    assertThat(open.replayAdmissionFence()).isEqualTo(started.replayAdmissionFence());
    assertThat(owner.reopen(open.replayAdmissionFence(), UUID.randomUUID())).isEqualTo(open);
    assertThat(admin.sync().keys(GatewayConnectTokenReplayContract.PREFIX + "probe:*")).isEmpty();
  }

  @Test
  @Order(2)
  void oneTokenConnectsOnceEvenWhenPresentedConcurrently() throws Exception {
    String token = token(open.replayAdmissionFence(), 0);
    Callable<String> attempt =
        () -> {
          try {
            return admission.admit(token, "request-1", "203.0.113.7");
          } catch (RefusedException refused) {
            return refused.refusal().name();
          }
        };
    List<String> answers;
    try (var executor = Executors.newFixedThreadPool(8)) {
      answers =
          executor.invokeAll(IntStream.range(0, 8).mapToObj(ignored -> attempt).toList()).stream()
              .map(java.util.concurrent.Future::resultNow)
              .toList();
    }

    assertThat(answers).filteredOn("REPLAYED"::equals).hasSize(7);
    String context =
        answers.stream().filter(answer -> !"REPLAYED".equals(answer)).findFirst().orElseThrow();
    var claims =
        GatewayFirstPartyConnectContextEnvelope.verify(
                context,
                keyId ->
                    gatewayKey.keyId().equals(keyId)
                        ? (RSAPublicKey) gatewayKeys.getPublic()
                        : null,
                System.currentTimeMillis(),
                0)
            .claims();
    assertThat(claims.canonicalClientAddress()).isEqualTo("203.0.113.7");
    assertThat(claims.replayAdmissionFence()).isEqualTo("" + open.replayAdmissionFence());
    assertThat(context.length()).isLessThan(8 * 1024);
    // The marker outlives the token, and nothing about the player is stored in Redis.
    var marker =
        GatewayConnectTokenReplayContract.replayKey(UUID.fromString(claims.connectTokenJti()));
    assertThat(admin.sync().get(marker)).isEqualTo("1");
    assertThat(admin.sync().pexpiretime(marker)).isGreaterThanOrEqualTo(claims.expiresAtMillis());
  }

  @Test
  @Order(3)
  void aLoggedOutExpiredForeignOrOldFenceTokenNeverConnects() throws Exception {
    String revoked = token(open.replayAdmissionFence(), 0);
    assertThat(admission.revoke(revoked, "another-request")).isFalse();
    assertThat(admission.revoke(revoked, "request-1")).isTrue();
    assertThat(admission.revoke(revoked, "request-1")).isTrue();
    assertRefused(revoked, Refusal.REPLAYED);

    assertRefused(token(open.replayAdmissionFence(), 31), Refusal.EXPIRED);
    assertRefused(token(open.replayAdmissionFence() - 1, 0), Refusal.RETRY_LATER);
    String tampered = token(open.replayAdmissionFence(), 0);
    int middle = tampered.length() / 2;
    assertRefused(
        tampered.substring(0, middle)
            + (tampered.charAt(middle) == 'A' ? 'B' : 'A')
            + tampered.substring(middle + 1),
        Refusal.INVALID_TOKEN);
    assertRefused("not-a-token", Refusal.INVALID_TOKEN);
  }

  @Test
  @Order(4)
  void aRefusalThatIsNotTheTokensFaultLeavesItUsable() throws Exception {
    String token = token(open.replayAdmissionFence(), 0);
    assertThatThrownBy(() -> admission.admit(token, "another-page", "203.0.113.7"))
        .isInstanceOfSatisfying(
            RefusedException.class,
            refused -> assertThat(refused.refusal()).isEqualTo(Refusal.OTHER_PAGE));

    var withoutKeys =
        new FirstPartyConnectAdmission(
            Set.of(ORIGIN),
            keyId -> {
              throw new AccountPublicJwksCache.InvalidJwksException();
            },
            owner,
            gatewayKey,
            0,
            Clock.systemUTC());
    // Logging out must not look finished while nobody could check the token.
    assertThatThrownBy(() -> withoutKeys.revoke(token, "request-1"))
        .isInstanceOfSatisfying(
            RefusedException.class,
            refused -> assertThat(refused.refusal()).isEqualTo(Refusal.RETRY_LATER));

    assertThat(admission.admit(token, "request-1", "203.0.113.7")).isNotBlank();
  }

  @Test
  @Order(5)
  void aFullLengthTokenFromAnAccountWhoseClockIsAheadConnects() throws Exception {
    var tolerant =
        new FirstPartyConnectAdmission(
            Set.of(ORIGIN),
            ignored -> (RSAPublicKey) accountKeys.getPublic(),
            new ConnectTokenReplayOwner(
                connections,
                new ConnectTokenReplayOwner.Settings(
                    GatewayConnectTokenReplayContract.REPLAY_DOMAIN, 5_000, 1, 2_000),
                new SimpleMeterRegistry()),
            gatewayKey,
            5_000,
            Clock.systemUTC());

    var context =
        tolerant.admit(token(open.replayAdmissionFence(), -3), "request-1", "203.0.113.7");

    var claims =
        GatewayFirstPartyConnectContextEnvelope.verify(
                context,
                ignored -> (RSAPublicKey) gatewayKeys.getPublic(),
                System.currentTimeMillis(),
                0)
            .claims();
    assertThat(claims.expiresAtMillis() - claims.issuedAtMillis())
        .isEqualTo(GameplayConnectToken.MAX_LIFETIME_SECONDS * 1_000L);
  }

  @Test
  @Order(6)
  void aWriteThatIsNotDurableEnoughClosesAdmissionUnderAHigherFence() throws Exception {
    String token = token(open.replayAdmissionFence(), 0);

    assertThatThrownBy(() -> owner(2).consume(verified(token)))
        .isInstanceOf(ReplayUnavailableException.class);

    Readiness closed = owner.observe();
    assertThat(closed.state()).isEqualTo(State.QUARANTINED);
    assertThat(closed.replayAdmissionFence()).isGreaterThan(open.replayAdmissionFence());
    assertRefused(token(open.replayAdmissionFence(), 0), Refusal.RETRY_LATER);
  }

  @Test
  @Order(7)
  void aLostReplyClosesAdmissionButARefusalChangesNothing() throws Exception {
    Readiness before = owner.observe();
    var token = verified(token(before.replayAdmissionFence(), 0));
    assertThatThrownBy(() -> owner.consume(token)).isInstanceOf(ReplayUnavailableException.class);
    assertThat(owner.observe()).isEqualTo(before);

    assertThatThrownBy(() -> losing("eval", 1).consume(token))
        .isInstanceOf(ReplayUnavailableException.class);
    Readiness afterConsume = owner.observe();
    assertThat(afterConsume.replayAdmissionFence()).isGreaterThan(before.replayAdmissionFence());

    assertThatThrownBy(() -> losing("eval", 1).revoke(token))
        .isInstanceOf(ReplayUnavailableException.class);
    Readiness afterRevoke = owner.observe();
    assertThat(afterRevoke.replayAdmissionFence())
        .isGreaterThan(afterConsume.replayAdmissionFence());

    // Only the last acknowledgement is lost.
    endQuarantine();
    assertThatThrownBy(() ->
            losing("dispatch", 2).reopen(afterRevoke.replayAdmissionFence(), UUID.randomUUID()))
        .isInstanceOf(ReplayUnavailableException.class);
    Readiness afterReopen = owner.observe();
    assertThat(afterReopen.state()).isEqualTo(State.QUARANTINED);
    assertThat(afterReopen.replayAdmissionFence())
        .isGreaterThan(afterRevoke.replayAdmissionFence());
  }

  @Test
  @Order(8)
  void aSpentTokenWhoseReplyIsLostStaysSpentAndClosesAdmission() throws Exception {
    Readiness reopened = reopened();
    var token = verified(token(reopened.replayAdmissionFence(), 0));

    assertThatThrownBy(() -> losing("eval", 1).consume(token))
        .isInstanceOf(ReplayUnavailableException.class);

    assertThat(admin.sync().get(marker(token))).isEqualTo("1");
    Readiness closed = owner.observe();
    assertThat(closed.state()).isEqualTo(State.QUARANTINED);
    assertThat(closed.replayAdmissionFence()).isGreaterThan(reopened.replayAdmissionFence());
  }

  @Test
  @Order(9)
  void aQuarantineThatRedisCouldNotTakeAtOnceStartsBeforeAnythingElse() throws Exception {
    Readiness reopened = reopened();
    var token = verified(token(reopened.replayAdmissionFence(), 0));
    // The reply is lost, and so is the connection that should have started the quarantine.
    var interrupted = losing("eval", 1, 2);
    assertThatThrownBy(() -> interrupted.consume(token))
        .isInstanceOf(ReplayUnavailableException.class);
    assertThat(owner.observe()).isEqualTo(reopened);

    Readiness closed = interrupted.observe();

    assertThat(closed.state()).isEqualTo(State.QUARANTINED);
    assertThat(closed.replayAdmissionFence()).isGreaterThan(reopened.replayAdmissionFence());
    assertThat(interrupted.observe()).isEqualTo(closed);
  }

  @Test
  @Order(10)
  void nothingRunsWhileAnOwedQuarantineIsStillStarting() throws Exception {
    Readiness reopened = reopened();
    var token = verified(token(reopened.replayAdmissionFence(), 0));
    var starting = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var interrupted =
        losing(
            "eval",
            1,
            2,
            () -> {
              starting.countDown();
              assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
              return null;
            });
    assertThatThrownBy(() -> interrupted.consume(token))
        .isInstanceOf(ReplayUnavailableException.class);

    try (var threads = Executors.newFixedThreadPool(2)) {
      try {
        var first = threads.submit(interrupted::observe);
        assertThat(starting.await(20, TimeUnit.SECONDS)).isTrue();
        var second = threads.submit(interrupted::observe);
        assertThatThrownBy(() -> second.get(1, TimeUnit.SECONDS))
            .isInstanceOf(TimeoutException.class);
        release.countDown();

        assertThat(first.get(20, TimeUnit.SECONDS).state()).isEqualTo(State.QUARANTINED);
        assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(first.get());
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  @Order(11)
  void aRedisAlmostOutOfMemoryStaysClosedAfterItHasRoomAgain() throws Exception {
    Readiness reopened = reopened();
    long used =
        Long.parseLong(
            admin
                .sync()
                .info("memory")
                .lines()
                .filter(line -> line.startsWith("used_memory:"))
                .findFirst()
                .orElseThrow()
                .substring("used_memory:".length())
                .trim());
    admin.sync().configSet("maxmemory", Long.toString(used + used / 20L));
    try {
      assertRefused(token(reopened.replayAdmissionFence(), 0), Refusal.RETRY_LATER);
      assertThatThrownBy(owner::observe).isInstanceOf(ReplayUnavailableException.class);
    } finally {
      admin.sync().configSet("maxmemory", "0");
    }
    Readiness closed = owner.observe();
    assertThat(closed.state()).isEqualTo(State.QUARANTINED);
    assertThat(closed.replayAdmissionFence()).isGreaterThan(reopened.replayAdmissionFence());
  }

  @Test
  @Order(12)
  void aNewQuarantineDuringTheReopenAcknowledgementWins() throws Exception {
    endQuarantine();
    var before = owner.observe();
    var token = verified(token(before.replayAdmissionFence(), 0));
    var acknowledgements = new AtomicInteger();
    var newer = new AtomicReference<Readiness>();
    var metrics = new SimpleMeterRegistry();
    try {
      var operator =
          observingReopen(
              metrics,
              (name, call) -> {
                Object answer = call.call();
                if (name.equals("dispatch") && acknowledgements.incrementAndGet() == 2) {
                  // After Redis acknowledges REOPEN but before the operator sees that reply,
                  // another Gateway loses a write reply and starts a real new quarantine.
                  assertThatThrownBy(() -> losing("eval", 1).revoke(token))
                      .isInstanceOf(ReplayUnavailableException.class);
                  newer.set(owner.observe());
                }
                return answer;
              });
      assertThatThrownBy(() -> operator.reopen(before.replayAdmissionFence(), UUID.randomUUID()))
          .isInstanceOf(ReopenRefusedException.class);
      assertThat(acknowledgements.get()).isEqualTo(2);
      assertThat(newer.get().state()).isEqualTo(State.QUARANTINED);
      assertThat(newer.get().replayAdmissionFence()).isGreaterThan(before.replayAdmissionFence());
      assertThat(owner.observe()).isEqualTo(newer.get());
      assertNoExit(metrics);
    } finally {
      metrics.close();
    }
  }

  @Test
  @Order(13)
  void risingMemoryAfterTheProbeKeepsTheSameQuarantine() {
    endQuarantine();
    var before = owner.observe();
    var infos = new AtomicInteger();
    var writes = new AtomicInteger();
    var metrics = new SimpleMeterRegistry();
    try {
      var operator =
          observingReopen(
              metrics,
              (name, call) -> {
                Object answer = call.call();
                if (name.equals("eval")) writes.incrementAndGet();
                if (!name.equals("info")) return answer;
                // Keep the real server identity and durability evidence. Vary only the memory
                // readings.
                String used = infos.incrementAndGet() == 1 ? "89" : "95";
                return ((String) answer)
                    .replaceFirst("(?m)^maxmemory:[0-9]+", "maxmemory:100")
                    .replaceFirst("(?m)^used_memory:[0-9]+", "used_memory:" + used);
              });
      assertThatThrownBy(() -> operator.reopen(before.replayAdmissionFence(), UUID.randomUUID()))
          .isInstanceOf(ReplayUnavailableException.class)
          .hasMessageContaining("redis_capacity");
      assertThat(infos.get()).isEqualTo(2);
      assertThat(writes.get()).isEqualTo(2); // Only the probe write and cleanup.
      assertThat(owner.observe()).isEqualTo(before);
      assertNoExit(metrics);
    } finally {
      metrics.close();
    }
  }

  private static void assertNoExit(SimpleMeterRegistry metrics) {
    assertThat(metrics.find("gateway.connect_token.replay_quarantine_exits_total").counter())
        .isNull();
    assertThat(metrics.find("gateway.connect_token.replay_quarantine_duration_seconds").timer())
        .isNull();
  }

  private static ConnectTokenReplayOwner observingReopen(
      SimpleMeterRegistry metrics, Interception hook) {
    var opened = new AtomicInteger();
    return new ConnectTokenReplayOwner(
        () -> {
          assertThat(opened.incrementAndGet()).isOne();
          var connection = connections.open();
          var commands = intercepted(RedisCommands.class, connection.sync(), hook);
          return intercepted(
              StatefulRedisConnection.class,
              connection,
              (name, call) -> name.equals("sync") ? commands : call.call());
        },
        new ConnectTokenReplayOwner.Settings(
            GatewayConnectTokenReplayContract.REPLAY_DOMAIN, 0, 1, 2_000),
        metrics);
  }

  @Test
  @Order(14)
  void aChangedProcessOrUnsupportedServerAfterTheProbeCannotReopen() {
    endQuarantine();
    var before = owner.observe();
    for (String change :
        List.of(
            "run_id:other",
            "redis_version:7.1.0",
            "role:replica",
            "aof_enabled:0",
            "aof_last_write_status:err",
            "maxmemory_policy:allkeys-lru")) {
      var reads = new AtomicInteger();
      var metrics = new SimpleMeterRegistry();
      try {
        var operator =
            observingReopen(
                metrics,
                (name, call) -> {
                  Object answer = call.call();
                  if (!name.equals("info") || reads.incrementAndGet() == 1) return answer;
                  return answer + "\r\n" + change + "\r\n";
                });
        assertThatThrownBy(() -> operator.reopen(before.replayAdmissionFence(), UUID.randomUUID()))
            .as(change)
            .isInstanceOf(ReplayUnavailableException.class);
        assertThat(reads.get()).isEqualTo(2);
        assertThat(owner.observe()).isEqualTo(before);
        assertNoExit(metrics);
      } finally {
        metrics.close();
      }
    }
  }

  @Test
  @Order(15)
  void losingTheRecordStartsAHigherFenceAndAMalformedOneChangesNothing() {
    long earlier = owner.observe().replayAdmissionFence();
    admin.sync().del(GatewayConnectTokenReplayContract.READINESS_KEY);
    assertThat(owner.observe().replayAdmissionFence()).isGreaterThan(earlier);

    admin.sync().hset(GatewayConnectTokenReplayContract.READINESS_KEY, "state", "HALF_OPEN");
    assertThatThrownBy(owner::observe).isInstanceOf(ReplayUnavailableException.class);
    assertThat(admin.sync().hget(GatewayConnectTokenReplayContract.READINESS_KEY, "state"))
        .isEqualTo("HALF_OPEN");
  }

  /** As if the current quarantine had already ended. */
  private static void endQuarantine() {
    long now = System.currentTimeMillis();
    admin
        .sync()
        .hset(
            GatewayConnectTokenReplayContract.READINESS_KEY,
            Map.of(
                GatewayConnectTokenReplayContract.QUARANTINE_CUTOFF_IAT,
                Long.toString(now / 1_000L - 60L),
                GatewayConnectTokenReplayContract.QUARANTINE_STARTED_AT,
                Long.toString(now - 60_000L),
                GatewayConnectTokenReplayContract.QUARANTINE_UNTIL,
                Long.toString(now - 1_000L)));
  }

  private static Readiness reopened() {
    endQuarantine();
    return owner.reopen(owner.observe().replayAdmissionFence(), UUID.randomUUID());
  }

  private static String marker(GameplayConnectToken.Verified token) {
    return GatewayConnectTokenReplayContract.replayKey(
        UUID.fromString(token.source().connectTokenJti()));
  }

  private static ConnectTokenReplayOwner losing(String method, int nth) {
    return losing(method, nth, 0);
  }

  private static ConnectTokenReplayOwner losing(String method, int nth, int failedOpen) {
    return losing(method, nth, failedOpen, () -> null);
  }

  /**
   * An owner that never sees the reply to its nth call of one Redis method, and that cannot open
   * its {@code failedOpen}th connection. Every later call of the method waits for {@code before}.
   */
  private static ConnectTokenReplayOwner losing(
      String method, int nth, int failedOpen, Callable<?> before) {
    var calls = new AtomicInteger();
    var opens = new AtomicInteger();
    return new ConnectTokenReplayOwner(
        () -> {
          if (opens.incrementAndGet() == failedOpen) {
            throw new RedisConnectionException("Redis is unreachable");
          }
          var connection = connections.open();
          var commands = connection.sync();
          var lossy =
              intercepted(
                  RedisCommands.class,
                  commands,
                  (name, call) -> {
                    if (!name.equals(method)) return call.call();
                    int current = calls.incrementAndGet();
                    if (current > nth) before.call();
                    if (current != nth) return call.call();
                    try {
                      call.call();
                    } catch (RedisCommandExecutionException refused) {
                      // The caller cannot tell this from a write either.
                    }
                    throw new RedisCommandTimeoutException("The reply was lost");
                  });
          return intercepted(
              StatefulRedisConnection.class,
              connection,
              (name, call) -> name.equals("sync") ? lossy : call.call());
        },
        new ConnectTokenReplayOwner.Settings(
            GatewayConnectTokenReplayContract.REPLAY_DOMAIN, 0, 1, 2_000),
        new SimpleMeterRegistry());
  }

  @FunctionalInterface
  private interface Interception {
    Object answer(String method, Callable<Object> call) throws Exception;
  }

  @SuppressWarnings("unchecked")
  private static <T> T intercepted(Class<? super T> type, T target, Interception interception) {
    return (T)
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (proxy, method, arguments) ->
                interception.answer(
                    method.getName(),
                    () -> {
                      try {
                        return method.invoke(target, arguments);
                      } catch (InvocationTargetException failure) {
                        throw (RuntimeException) failure.getCause();
                      }
                    }));
  }

  private static void assertRefused(String token, Refusal refusal) {
    assertThatThrownBy(() -> admission.admit(token, "request-1", "203.0.113.7"))
        .isInstanceOfSatisfying(
            RefusedException.class, refused -> assertThat(refused.refusal()).isEqualTo(refusal));
  }

  private static GameplayConnectToken.Verified verified(String token) {
    return GameplayConnectToken.verify(
        token, ignored -> (RSAPublicKey) accountKeys.getPublic(), System.currentTimeMillis(), 0);
  }

  private static String token(long fence, long ageSeconds) throws Exception {
    return ConnectTokenTestSupport.token(accountKeys, fence, ageSeconds);
  }
}
