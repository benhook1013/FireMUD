package net.firedevops.firemud.accountservice.service.auth;

import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.firedevops.firemud.accountservice.config.AccountCredentialAbuseConfiguration;
import org.jooq.DSLContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/** Explicit disposable Cache/Rate-Limit composition. Never takes a Coordination endpoint. */
public final class AccountCredentialAbuseCacheFixture implements AutoCloseable {
  // This fixture follows the abuse scripts' exact 8.10.3 qualification, not the general cache pin.
  // The digest is the former shared official Redis pin from c01782e7c898.
  public static final DockerImageName QUALIFIED_REDIS_IMAGE =
      DockerImageName.parse(
          "redis:8.10-alpine@sha256:7958cfbb9d152f87dadfbc89f1b0b15938f0b81ff8982feb327476f4911935c3");
  private static final long WINDOW_SECONDS = 60;
  static final String QUALIFIED_REDIS_VERSION_LINE = "redis_version:8.10.3\r\n";

  private static final long PROCESS_BYTES = 256L * 1024 * 1024;
  private final String policyScope = "receiving-" + UUID.randomUUID();
  private final Object applicationCustody = new Object();
  private final Set<StatefulRedisConnection<byte[], byte[]>> applicationConnections =
      new HashSet<>();
  private boolean applicationAvailable = true;
  private RedisClient client;
  private StatefulRedisConnection<byte[], byte[]> probeConnection;
  private AccountCredentialAbuseSubjectKeys.DigestKey key;
  private AccountCredentialAbuseService service;

  public static CacheContainer container() {
    return new CacheContainer();
  }

  /** The disposable administration credential belongs to this container, not the application. */
  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EQ_DOESNT_OVERRIDE_EQUALS",
      justification = "Fixture credential custody does not change Testcontainers equality.")
  public static final class CacheContainer extends GenericContainer<CacheContainer> {
    private final String adminPassword = UUID.randomUUID().toString();

    private CacheContainer() {
      super(QUALIFIED_REDIS_IMAGE);
      withLabel("firemud.proof", "account-shared-abuse")
          .withLabel(
              "firemud.proof.run", System.getenv().getOrDefault("GITHUB_RUN_ID", "local-unrun"))
          .withExposedPorts(6379)
          .withStartupTimeout(Duration.ofSeconds(30))
          .withCreateContainerCmdModifier(command ->
              Objects.requireNonNull(command.getHostConfig())
                  .withMemory(PROCESS_BYTES)
                  .withMemorySwap(PROCESS_BYTES)
                  .withPidsLimit(128L))
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--requirepass",
              adminPassword,
              "--save",
              "",
              "--appendonly",
              "no",
              "--maxmemory",
              "16mb",
              "--maxmemory-policy",
              "allkeys-lru",
              "--cluster-enabled",
              "no");
    }

    public SubjectInspector openSubjectInspector() {
      if (!isRunning()) {
        throw new IllegalStateException("Disposable Cache is not running");
      }
      var client =
          RedisClient.create(
              RedisURI.Builder.redis(getHost(), getMappedPort(6379))
                  .withTimeout(Duration.ofSeconds(2))
                  .withAuthentication("default", adminPassword)
                  .build());
      try {
        return new SubjectInspector(client, client.connect());
      } catch (RuntimeException | Error failure) {
        try {
          client.shutdown();
        } catch (RuntimeException | Error cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }
  }

  public static final class SubjectInspector implements AutoCloseable {
    private static final String SUBJECT_PREFIX =
        AccountCredentialAbuseSubjectKeys.PREFIX + "subject:";
    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connection;

    private SubjectInspector(
        RedisClient client, StatefulRedisConnection<String, String> connection) {
      this.client = client;
      this.connection = connection;
    }

    public List<String> keys() {
      return connection.sync().keys(SUBJECT_PREFIX + "*");
    }

    public String value(String key) {
      return connection.sync().get(requireSubjectKey(key));
    }

    public long ttlMillis(String key) {
      return connection.sync().pttl(requireSubjectKey(key));
    }

    private static String requireSubjectKey(String key) {
      if (!key.startsWith(SUBJECT_PREFIX)) {
        throw new IllegalArgumentException("Expected a subject key");
      }
      return key;
    }

    @Override
    public void close() {
      try {
        connection.close();
      } finally {
        client.shutdown();
      }
    }
  }

  /** The test owns a separate container returned by container(); nothing starts implicitly. */
  public AccountCredentialAbuseCacheFixture(CacheContainer cache) {
    if (!cache.isRunning()
        || !Long.valueOf(PROCESS_BYTES)
            .equals(cache.getContainerInfo().getHostConfig().getMemory()))
      throw new IllegalArgumentException("Bounded run-owned cache required");
    String password = UUID.randomUUID().toString(); // Disposable fixture credential only.
    String principal = AccountCredentialAbuseRedisScriptContribution.PRINCIPAL;
    var address =
        RedisURI.Builder.redis(cache.getHost(), cache.getMappedPort(6379))
            .withTimeout(Duration.ofSeconds(2));
    requireAuthentication(address.build());
    var admin =
        RedisClient.create(address.withAuthentication("default", cache.adminPassword).build());
    try (var adminConnection = admin.connect(ByteArrayCodec.INSTANCE)) {
      if (!adminConnection.sync().info("server").contains(QUALIFIED_REDIS_VERSION_LINE))
        throw new IllegalStateException("Exact Redis fixture version required");
      adminConnection
          .sync()
          .aclSetuser(
              principal,
              new AclSetuserArgs()
                  .reset()
                  .on()
                  .addPassword(password)
                  .keyPattern(AccountCredentialAbuseSubjectKeys.PREFIX + "*")
                  .addCommand(CommandType.HELLO)
                  .addCommand(CommandType.PING)
                  .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
                  .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
                  .addCommand(CommandType.SCRIPT, CommandKeyword.LOAD)
                  .addCommand(CommandType.EVALSHA)
                  .addCommand(CommandType.INFO)
                  .addCommand(CommandType.TIME)
                  .addCommand(CommandType.DBSIZE)
                  .addCommand(CommandType.STRLEN)
                  .addCommand(CommandType.GET)
                  .addCommand(CommandType.SET)
                  .addCommand(CommandType.MEMORY, CommandKeyword.USAGE)
                  .addCommand(CommandType.DEL)
                  .addCommand(CommandType.PEXPIRETIME));
    } finally {
      admin.shutdown();
    }
    try {
      var ownerEndpoint =
          RedisURI.Builder.redis(cache.getHost(), cache.getMappedPort(6379))
              .withAuthentication(principal, password)
              .withTimeout(Duration.ofSeconds(2))
              .build();
      client = RedisClient.create(ownerEndpoint);
      client.setOptions(ClientOptions.builder().autoReconnect(false).build());
      var connection = client.connect(ByteArrayCodec.INSTANCE);
      applicationConnections.add(connection);
      probeConnection = client.connect(ByteArrayCodec.INSTANCE);
      key = new AccountCredentialAbuseSubjectKeys.DigestKey("test-key", new byte[32]);
      Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
      // Synthetic receiving values only. No production policy defaults or protected delivery claim.
      var policy =
          new AccountCredentialAbusePolicy(
              policyScope,
              now.minusSeconds(60),
              now.plusSeconds(3600),
              Duration.ofSeconds(WINDOW_SECONDS),
              Duration.ofSeconds(120),
              2,
              512,
              64L * 1024 * 1024,
              4096,
              1000,
              10000,
              Duration.ofSeconds(2),
              Duration.ofSeconds(5),
              Duration.ofSeconds(10),
              Duration.ofSeconds(1),
              List.of(
                  new AccountCredentialAbusePolicy.Rule(3, 2, 0, Duration.ofSeconds(1)),
                  new AccountCredentialAbusePolicy.Rule(3, 2, 10, Duration.ofSeconds(5))));
      service =
          AccountCredentialAbuseConfiguration.controlledRecovering(
              AccountCredentialAbusePolicySource.controlled(policy, key),
              connection,
              () -> openApplicationConnection(ownerEndpoint),
              Clock.systemUTC());
    } catch (RuntimeException | Error failure) {
      try {
        close();
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private static void requireAuthentication(RedisURI endpoint) {
    var unauthenticated = RedisClient.create(endpoint);
    try (var connection = unauthenticated.connect(ByteArrayCodec.INSTANCE)) {
      connection.sync().ping();
      throw new IllegalStateException("Disposable Cache administrator must require authentication");
    } catch (RedisException denied) {
      for (Throwable cause = denied; cause != null; cause = cause.getCause()) {
        if (cause.getMessage() != null && cause.getMessage().contains("NOAUTH")) return;
      }
      throw denied;
    } finally {
      unauthenticated.shutdown();
    }
  }

  private CompletableFuture<StatefulRedisConnection<byte[], byte[]>> openApplicationConnection(
      RedisURI endpoint) {
    synchronized (applicationCustody) {
      if (!applicationAvailable) return CompletableFuture.failedFuture(applicationUnavailable());
    }
    return client
        .connectAsync(ByteArrayCodec.INSTANCE, endpoint)
        .thenCompose(connection -> {
          synchronized (applicationCustody) {
            if (applicationAvailable) {
              applicationConnections.removeIf(held -> !held.isOpen());
              applicationConnections.add(connection);
              return CompletableFuture.completedFuture(connection);
            }
          }
          // Lettuce can complete this on its event loop. Close without blocking it.
          return connection
              .closeAsync()
              .thenCompose(ignored -> CompletableFuture.failedFuture(applicationUnavailable()));
        })
        .toCompletableFuture();
  }

  private static IllegalStateException applicationUnavailable() {
    return new IllegalStateException("Fixture owner unavailable");
  }

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "The receiving fixture shares its single owned admission service.")
  public AccountCredentialAbuseService service() {
    return service;
  }

  /** Explicit disposable PostgreSQL fixture seed; runtime composition never writes the pin. */
  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "The receiving fixture uses this same admission service after seeding.")
  public AccountCredentialAbuseService pinAndService(DSLContext dsl) {
    dsl.execute(
        "INSERT INTO account_credential_admission_generation"
            + " (singleton,policy_scope,digest_key_id,window_millis) VALUES (TRUE,?,?,?)",
        policyScope,
        key.id(),
        Duration.ofSeconds(WINDOW_SECONDS).toMillis());
    return service;
  }

  /** Start a bounded receiving test with room before the next shared Redis window. */
  public long awaitAdmissionWindowHeadroom() throws InterruptedException {
    long stop = System.nanoTime() + Duration.ofSeconds(12).toNanos();
    while (true) {
      long seconds = admissionServerSecond();
      long secondsUntilRollover = WINDOW_SECONDS - Math.floorMod(seconds, WINDOW_SECONDS);
      if (secondsUntilRollover > 10) return Math.floorDiv(seconds, WINDOW_SECONDS);
      long remaining = stop - System.nanoTime();
      if (remaining <= 0) {
        throw new AssertionError("No Redis admission window with enough test headroom");
      }
      // One final bounded TIME read after the sleep may observe the new window.
      Thread.sleep(
          Duration.ofNanos(
              Math.min(remaining, Duration.ofSeconds(secondsUntilRollover).toNanos())));
    }
  }

  public long admissionWindow() {
    return Math.floorDiv(admissionServerSecond(), WINDOW_SECONDS);
  }

  private long admissionServerSecond() {
    var time = probeConnection.sync().time();
    return Long.parseLong(new String(time.getFirst(), java.nio.charset.StandardCharsets.US_ASCII));
  }

  /** Hold this fixture's application transport down without touching Cache or Coordination data. */
  public void makeApplicationUnavailable() {
    List<StatefulRedisConnection<byte[], byte[]>> held;
    synchronized (applicationCustody) {
      applicationAvailable = false;
      held = List.copyOf(applicationConnections);
      applicationConnections.clear();
    }
    CompletableFuture<?>[] closing =
        held.stream().map(StatefulRedisConnection::closeAsync).toArray(CompletableFuture<?>[]::new);
    CompletableFuture.allOf(closing).join();
  }

  @Override
  public void close() {
    try {
      makeApplicationUnavailable();
    } finally {
      try {
        if (probeConnection != null) probeConnection.close();
      } finally {
        try {
          if (client != null) client.shutdown();
        } finally {
          if (key != null) key.close();
        }
      }
    }
  }
}
