package integration.net.firedevops.firemud.springcloudgateway.connecttoken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.CommandType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.Readiness;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.State;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import net.firedevops.firemud.common.security.GatewayConnectContextKeys;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AuthorityTuple;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GameplayConnectSource;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewaySigningKey;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner.ReopenRefusedException;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner.ReplayUnavailableException;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission.Refusal;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission.RefusedException;
import net.firedevops.firemud.springcloudgateway.connecttoken.GatewayCoordinationConnections;
import net.firedevops.firemud.test.TestContainerImages;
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
  private static final String KEY_ID = "account-key";
  private static final String ORIGIN = "https://play.example.test";
  private static final Network NETWORK = Network.newNetwork();
  private static final GenericContainer<?> PRIMARY =
      redis().withNetworkAliases(PRIMARY_ALIAS).withExposedPorts(6379);
  private static final GenericContainer<?> REPLICA =
      redis("--replicaof", PRIMARY_ALIAS, "6379").dependsOn(PRIMARY);

  private static KeyPair accountKeys;
  private static GatewaySigningKey gatewayKey;
  private static KeyPair gatewayKeys;
  private static RedisClient administrator;
  private static StatefulRedisConnection<String, String> admin;
  private static GatewayCoordinationConnections connections;
  private static ConnectTokenReplayOwner owner;
  private static FirstPartyConnectAdmission admission;
  private static Readiness open;

  private static GenericContainer<?> redis(String... extra) {
    var command =
        new java.util.ArrayList<>(
            List.of(
                "redis-server",
                "--bind",
                "0.0.0.0",
                "--protected-mode",
                "no",
                "--appendonly",
                "yes",
                "--appendfsync",
                "always",
                "--maxmemory-policy",
                "noeviction"));
    command.addAll(List.of(extra));
    return new GenericContainer<>(TestContainerImages.redis())
        .withNetwork(NETWORK)
        .withCommand(command.toArray(String[]::new));
  }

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
    acl(admin);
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

  /** Exactly the permissions {@code first_walk_keys.py} installs for this user. */
  private static void acl(StatefulRedisConnection<String, String> connection) {
    var arguments = new CommandArgs<>(StringCodec.UTF8).add("SETUSER");
    List.of(
            GatewayConnectTokenReplayContract.PRINCIPAL,
            "reset",
            "on",
            ">" + PASSWORD,
            "~" + GatewayConnectTokenReplayContract.PREFIX + "*",
            "-@all",
            "+hello",
            "+ping",
            "+client|setinfo",
            "+acl|whoami",
            "+info",
            "+eval",
            "+waitaof",
            "+time",
            "+get",
            "+set",
            "+del",
            "+exists",
            "+pexpiretime",
            "+hget",
            "+hmget",
            "+hgetall",
            "+hset")
        .forEach(arguments::add);
    connection.sync().dispatch(CommandType.ACL, new StatusOutput<>(StringCodec.UTF8), arguments);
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
    open = owner.reopen(started.replayAdmissionFence(), UUID.randomUUID());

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
            return admission.admit(token, "203.0.113.7");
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
  void aWriteThatIsNotDurableEnoughClosesAdmissionUnderAHigherFence() throws Exception {
    String token = token(open.replayAdmissionFence(), 0);
    var verified =
        GameplayConnectToken.verify(
            token,
            ignored -> (RSAPublicKey) accountKeys.getPublic(),
            System.currentTimeMillis(),
            0);

    assertThatThrownBy(() -> owner(2).consume(verified))
        .isInstanceOf(ReplayUnavailableException.class);

    Readiness closed = owner.observe();
    assertThat(closed.state()).isEqualTo(State.QUARANTINED);
    assertThat(closed.replayAdmissionFence()).isGreaterThan(open.replayAdmissionFence());
    assertRefused(token(open.replayAdmissionFence(), 0), Refusal.RETRY_LATER);
  }

  @Test
  @Order(5)
  void losingTheRecordStartsAHigherFenceAndAMalformedOneChangesNothing() {
    long earlier = owner.observe().replayAdmissionFence();
    admin.sync().del(GatewayConnectTokenReplayContract.READINESS_KEY);
    assertThat(owner.observe().replayAdmissionFence()).isGreaterThan(earlier);

    admin.sync().hset(GatewayConnectTokenReplayContract.READINESS_KEY, "state", "HALF_OPEN");
    assertThatThrownBy(owner::observe).isInstanceOf(ReplayUnavailableException.class);
    assertThat(admin.sync().hget(GatewayConnectTokenReplayContract.READINESS_KEY, "state"))
        .isEqualTo("HALF_OPEN");
  }

  private static void assertRefused(String token, Refusal refusal) {
    assertThatThrownBy(() -> admission.admit(token, "203.0.113.7"))
        .isInstanceOfSatisfying(
            RefusedException.class, refused -> assertThat(refused.refusal()).isEqualTo(refusal));
  }

  /** Signed as Account signs it, with a scope as long as a real one. */
  private static String token(long fence, long ageSeconds) throws Exception {
    long issuedAt = System.currentTimeMillis() / 1_000L - ageSeconds;
    UUID tenant = UUID.randomUUID();
    String tenantText = tenant.toString();
    var source =
        new GameplayConnectSource(
            UUID.randomUUID(),
            tenant,
            UUID.randomUUID(),
            "world",
            "production",
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            "1",
            "1",
            "s".repeat(1_200),
            "request-1",
            new AuthorityTuple(
                "1",
                "1",
                Map.of(tenantText, "1"),
                Map.of(tenantText, "1"),
                List.of(),
                null,
                Map.of()),
            Map.of(tenantText, "1"),
            UUID.randomUUID().toString(),
            Long.toString(fence),
            null,
            null,
            issuedAt + GameplayConnectToken.MAX_LIFETIME_SECONDS);
    String input =
        GameplayConnectToken.signingInput(KEY_ID, GameplayConnectToken.claims(source, issuedAt));
    var signer = Signature.getInstance("SHA256withRSA");
    signer.initSign(accountKeys.getPrivate());
    signer.update(input.getBytes(StandardCharsets.US_ASCII));
    return GameplayConnectToken.compact(input, signer.sign());
  }
}
