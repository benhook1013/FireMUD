package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotEvidence;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec.ReadRequest;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Installs the ordinary first-walk issuer through the real SQL and Redis owners, including a real
 * Redis restart. World's registration and Account's issuer snapshot are controlled inputs.
 */
@Testcontainers(disabledWithoutDocker = true)
class OrdinaryFirstWalkIssuerBootstrapIntegrationTest {
  private static final String MIGRATIONS =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();
  private static final String PRINCIPAL = "gamesession_coord_app";

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  private static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis())
          .withExposedPorts(6379)
          .withCommand("redis-server", "--appendonly", "yes", "--appendfsync", "always");

  @TempDir Path directory;
  private final AccountIssuerAuthoritySourceClient account =
      mock(AccountIssuerAuthoritySourceClient.class);
  private String schema;
  private DSLContext dsl;
  private OrdinaryFirstWalkCohortTestFixture world;
  private PinnedRedisClient redis;

  @BeforeEach
  void setUp() throws Exception {
    schema = CanonicalGameplayIssuerTestFixtures.schemaName("gs_first_walk_issuer_");
    var dataSource = dataSource(schema);
    CanonicalGameplayIssuerTestFixtures.migrateSchema(dataSource, schema, MIGRATIONS, "1030");
    dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    CanonicalGameplayIssuerTestFixtures.establishActualLegacyDisposition(dsl);
    CanonicalGameplayIssuerTestFixtures.migrateSchema(dataSource, schema, MIGRATIONS, null);
    administrator(connection -> connection.flushall());
    world = new OrdinaryFirstWalkCohortTestFixture(directory);
    redis = connectOwner();
    when(account.read(any(), any()))
        .thenAnswer(call -> {
          ReadRequest request = call.getArgument(0);
          return new AccountIssuerSourceSnapshotEvidence(
              request.reconciliationOperationId(),
              request.targetNamespace(),
              "spiffe://firemud/ns/playable-dev/sa/game-session-service",
              request.issuerId(),
              "1",
              "1",
              AccountIssuerSourceSnapshotEvidence.ISSUER_STREAM_KEY,
              "0",
              Optional.empty());
        });
  }

  @AfterEach
  void tearDown() {
    if (redis != null) redis.shutdown(Duration.ZERO, Duration.ofSeconds(2));
    CanonicalGameplayIssuerTestFixtures.dropSchema(
        dataSource("public"), schema, "Could not drop the first-walk issuer test schema");
  }

  @Test
  void opensOnceRetriesExactlyAndNeedsANewRegistrationAfterARedisRestart() {
    Identity first = world.register(serverInfo());
    var opened = bootstrap("playable-dev").ensureOpen(first);
    assertThat(opened.registration()).isEqualTo(first);
    assertThat(opened.liveEpoch()).isEqualTo("1");
    var layout =
        new OrdinaryFirstWalkIssuerLayoutSource(currentness())
            .prepare(first, Deadline.after(5, TimeUnit.SECONDS), null)
            .layout();
    assertThat(layout.partitionCount()).isEqualTo(BigInteger.ONE);
    assertThat(layout.partitionCapacity()).isEqualTo(BigInteger.valueOf(128));
    assertThat(layout.mappingIdentity())
        .isEqualTo(CanonicalGameplayIssuerLayoutBootstrapIntent.MAPPING_IDENTITY);
    String installed = installedRows();
    assertThat(bootstrap("playable-dev").ensureOpen(first)).isEqualTo(opened);
    assertThat(installedRows()).isEqualTo(installed);

    String oldRunId = OrdinaryFirstWalkCohortTestFixture.info(serverInfo(), "run_id");
    restartRedis();
    assertThat(OrdinaryFirstWalkCohortTestFixture.info(serverInfo(), "run_id"))
        .isNotEqualTo(oldRunId);
    assertThatThrownBy(() -> bootstrap("playable-dev").ensureOpen(first))
        .hasMessageContaining("does not match World's current first-walk registration");
    assertThat(installedRows()).isEqualTo(installed);

    Identity second = world.register(serverInfo());
    var recovered = bootstrap("playable-dev").ensureOpen(second);
    assertThat(recovered)
        .isEqualTo(
            new OrdinaryFirstWalkIssuerBootstrap.Open(
                second, opened.anchorDigest(), opened.liveEpoch()));
    assertThat(installedRows()).isEqualTo(installed);
    assertThatThrownBy(() -> bootstrap("playable-dev").ensureOpen(first))
        .hasMessageContaining("not current");

    // An installed issuer whose partition disappeared is never quietly built again.
    administrator(connection -> connection.flushall());
    assertThatThrownBy(() -> bootstrap("playable-dev").ensureOpen(second))
        .isInstanceOf(IllegalStateException.class);
    long remainingKeys = administrator(connection -> connection.dbsize());
    assertThat(remainingKeys).isZero();
    assertThat(installedRows()).isEqualTo(installed);
  }

  @Test
  void refusesOtherNamespacesAnotherPodAndAnotherRedisBeforeInstallingAnything() throws Exception {
    assertThatThrownBy(() -> bootstrap("dev")).hasMessageContaining("only in playable-dev");
    Identity registration = world.register(serverInfo());

    Files.writeString(world.podUid, "00000000-0000-0000-0000-0000000000c9");
    assertThatThrownBy(() -> bootstrap("playable-dev").ensureOpen(registration))
        .hasMessageContaining("does not match");
    Files.writeString(world.podUid, "00000000-0000-0000-0000-0000000000c8");

    Identity foreign =
        world.register(serverInfo().replaceAll("run_id:[0-9a-f]{40}", "run_id:" + "a".repeat(40)));
    assertThatThrownBy(() -> bootstrap("playable-dev").ensureOpen(foreign))
        .hasMessageContaining("does not match");
    assertThat(dsl.fetchCount(DSL.table("game_session_canonical_issuer_layout_bootstrap_intent")))
        .isZero();
  }

  private OrdinaryFirstWalkIssuerBootstrap bootstrap(String namespace) {
    return new OrdinaryFirstWalkIssuerBootstrap(namespace, dsl, account, currentness());
  }

  private OrdinaryFirstWalkIssuerCurrentness currentness() {
    return new OrdinaryFirstWalkIssuerCurrentness(world, redis, world.podUid);
  }

  private String installedRows() {
    return List.of(
            "game_session_canonical_issuer_layout_bootstrap_intent",
            "game_session_canonical_issuer_installed_anchor",
            "game_session_canonical_issuer_bootstrap_partition_proof",
            "game_session_canonical_issuer_bootstrap_coverage_counter")
        .stream()
        .map(table ->
            table
                + dsl.fetch(
                        "SELECT to_jsonb(t)::text || t.xmin::text AS image FROM " + table + " t")
                    .getValues("image"))
        .toList()
        .toString();
  }

  private void restartRedis() {
    redis.shutdown(Duration.ZERO, Duration.ofSeconds(2));
    REDIS.getDockerClient().restartContainerCmd(REDIS.getContainerId()).exec();
    redis = connectOwner();
  }

  private PinnedRedisClient connectOwner() {
    String password = UUID.randomUUID().toString();
    administrator(connection ->
        connection.aclSetuser(
            PRINCIPAL,
            new AclSetuserArgs()
                .reset()
                .on()
                .addPassword(password)
                .keyPattern("session:game:index:issuer:*")
                .addCommand(CommandType.HELLO)
                .addCommand(CommandType.PING)
                .addCommand(CommandType.INFO)
                .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
                .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
                .addCommand(CommandType.SCRIPT, CommandKeyword.LOAD)
                .addCommand(CommandType.EVALSHA)
                .addCommand(CommandType.TYPE)
                .addCommand(CommandType.PTTL)
                .addCommand(CommandType.HGET)
                .addCommand(CommandType.HLEN)
                .addCommand(CommandType.HGETALL)
                .addCommand(CommandType.HSET)));
    return PinnedRedisClient.create(uri().withAuthentication(PRINCIPAL, password).build());
  }

  private String serverInfo() {
    return administrator(connection -> connection.info("server"));
  }

  private static <T> T administrator(
      Function<io.lettuce.core.api.sync.RedisCommands<String, String>, T> operation) {
    // A restarted container needs a moment before it accepts connections again.
    return org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .until(
            () -> {
              var client = RedisClient.create(uri().build());
              try (var connection = client.connect()) {
                return Optional.of(operation.apply(connection.sync()));
              } finally {
                client.shutdown(Duration.ZERO, Duration.ofSeconds(2));
              }
            },
            Optional::isPresent)
        .orElseThrow();
  }

  private static RedisURI.Builder uri() {
    // Docker assigns another published port on restart, so always ask for the current one.
    var ports =
        REDIS
            .getDockerClient()
            .inspectContainerCmd(REDIS.getContainerId())
            .exec()
            .getNetworkSettings()
            .getPorts()
            .getBindings();
    int port =
        ports.values().stream()
            .filter(java.util.Objects::nonNull)
            .mapToInt(bindings -> Integer.parseInt(bindings[0].getHostPortSpec()))
            .findFirst()
            .orElseThrow();
    return RedisURI.Builder.redis(REDIS.getHost(), port).withTimeout(Duration.ofSeconds(1));
  }

  private static DriverManagerDataSource dataSource(String schema) {
    return CanonicalGameplayIssuerTestFixtures.dataSource(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), schema);
  }
}
