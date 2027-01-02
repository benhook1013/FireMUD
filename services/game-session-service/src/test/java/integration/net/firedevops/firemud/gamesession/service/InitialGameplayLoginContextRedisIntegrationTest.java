package net.firedevops.firemud.gamesession.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Deadline;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.ProtocolKeyword;
import io.lettuce.core.protocol.ProtocolVersion;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.account.v1.AuthenticateRequest;
import net.firedevops.firemud.account.v1.AuthenticateResponse;
import net.firedevops.firemud.account.v1.GameplayLoginSourceContext;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.account.v1.InitialGameplayLoginTokenWitness;
import net.firedevops.firemud.account.v1.IssueDirectTextConnectScopeResponse;
import net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.gamesession.client.AccountClient;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayLoginAccountClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.GameplayWorldCatalog;
import net.firedevops.firemud.gamesession.command.text.GameplayWorldCatalog.RealmView;
import net.firedevops.firemud.gamesession.command.text.GameplayWorldCatalog.WorldView;
import net.firedevops.firemud.gamesession.command.text.ObservedDirectTextTransport;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof.Outcome;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest.OriginKind;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginDisposalResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginDisposalResult.Disposition;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginDisposalResult.ProofKind;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginJournalSnapshot;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerTestFixtures;
import net.firedevops.firemud.gamesession.repository.DirectTextAuthenticatedLobbyRepository;
import net.firedevops.firemud.gamesession.repository.InitialGameplayLoginCoordinationJournalRepository;
import net.firedevops.firemud.gamesession.repository.PinnedRedisClient;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisBinding.AcknowledgementPolicy;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisBinding.Profile;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyCustody;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Physical standalone AOF primary/replica, scoped ACL and PostgreSQL journal proof. Fresh PENDING
 * records use administrator seeding or the actual unregistered LOGIN owner in named compositions;
 * no trusted ingress producer is established. Lobby routing, transport and Account scope replies
 * remain controlled, without authenticated ingress or reset/replacement qualification.
 * Qualification is stipulated by the controlled external-authority fixture, including exclusion
 * through Account continuation; this is not genuine restore/promotion qualification, Cluster, TLS,
 * deployed custody, authenticated Account transport or LOGIN activation proof. ACK-loss injection
 * executes real WAITAOF, closes the pinned physical connection, then suppresses delivery to the
 * adapter. This is a controlled response-loss boundary, not a network packet-drop test; a separate
 * RESP2 socket relay drops a real WAITAOF response on the wire. The insufficient replica threshold
 * case is reported separately.
 */
@SuppressWarnings("resource")
class InitialGameplayLoginContextRedisIntegrationTest {
  private static final String PRINCIPAL = "gamesession_coord_app";
  private static final String ADMIN = "gs_initial_context_proof_admin";
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();
  private static final String BINDING = "test-owned-gs-coordination-primary";
  private static final int PORT = 6379;
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-10-05T10:00:00Z"), ZoneOffset.UTC);
  private static final long NOW = CLOCK.instant().getEpochSecond();
  private static final UUID ACCOUNT = UUID.fromString("4cae05e8-7a6b-4b14-9d44-665e3eec450b");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Network NETWORK = Network.newNetwork();
  private static final GenericContainer<?> PRIMARY =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .withNetworkAliases("gs-initial-context-primary")
          .withExposedPorts(PORT)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always");
  private static final GenericContainer<?> REPLICA =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .dependsOn(PRIMARY)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always",
              "--replicaof",
              "gs-initial-context-primary",
              "6379");
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>(TestContainerImages.postgres());
  private static final String CONTEXT_KEYS = "session:game:initial-context:v1:*";
  private static RedisClient bootstrap;
  private static RedisClient writer;
  private static RedisClient administrator;
  private static KeyPair keys;
  private final Set<String> ownedKeys = new LinkedHashSet<>();
  private StatefulRedisConnection<byte[], byte[]> adminConnection;
  private RedisCommands<byte[], byte[]> admin;
  private String schema;
  private DriverManagerDataSource journalDataSource;
  private InitialGameplayLoginCoordinationJournalRepository journal;

  @BeforeAll
  static void startOwnedPhysicalFixtures() throws Exception {
    assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker unavailable; native GS context proof skipped");
    PRIMARY.start();
    REPLICA.start();
    POSTGRES.start();
    bootstrap = redis(null, null);
    try (var connection = bootstrap.connect(ByteArrayCodec.INSTANCE)) {
      var commands = connection.sync();
      commands.aclSetuser(
          PRINCIPAL,
          new AclSetuserArgs()
              .reset()
              .on()
              .addPassword(PASSWORD)
              .keyPattern(InitialGameplayLoginContextRedisKeys.FAMILY_SCOPE + "*")
              .addCommand(CommandType.HELLO)
              .addCommand(CommandType.PING)
              .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
              .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
              .addCommand(CommandType.SCRIPT, CommandKeyword.LOAD)
              .addCommand(CommandType.EVALSHA)
              .addCommand(CommandType.GET)
              .addCommand(CommandType.SET)
              .addCommand(CommandType.DEL)
              .addCommand(CommandType.TYPE)
              .addCommand(CommandType.PTTL)
              .addCommand(CommandType.PEXPIRETIME));
      commands.dispatch(
          Keyword.ACL,
          new StatusOutput<>(ByteArrayCodec.INSTANCE),
          new CommandArgs<>(ByteArrayCodec.INSTANCE).add("SETUSER").add(PRINCIPAL).add("+waitaof"));
      commands.aclSetuser(
          ADMIN,
          new AclSetuserArgs()
              .reset()
              .on()
              .addPassword(ADMIN_PASSWORD)
              .keyPattern(InitialGameplayLoginContextRedisKeys.FAMILY_SCOPE + "*")
              .addCommand(CommandType.HELLO)
              .addCommand(CommandType.PING)
              .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
              .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
              .addCommand(CommandType.GET)
              .addCommand(CommandType.SET)
              .addCommand(CommandType.DEL)
              .addCommand(CommandType.KEYS)
              .addCommand(CommandType.PEXPIRE)
              .addCommand(CommandType.PEXPIRETIME));
      byte[] probe = ascii(InitialGameplayLoginContextRedisKeys.contextKey(UUID.randomUUID()));
      commands.set(probe, ascii("owned-aof-probe"));
      try {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        boolean ready = false;
        while (System.nanoTime() < deadline) {
          List<Object> counts =
              commands.dispatch(
                  Keyword.WAITAOF,
                  new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                  new CommandArgs<>(ByteArrayCodec.INSTANCE).add(1).add(1).add(500));
          if (counts.size() == 2
              && counts.get(0) instanceof Long local
              && local >= 1
              && counts.get(1) instanceof Long replicas
              && replicas >= 1) {
            ready = true;
            break;
          }
          Thread.sleep(50);
        }
        assertThat(ready).as("test-owned primary and replica AOF ready").isTrue();
      } finally {
        commands.del(List.of(probe).toArray(byte[][]::new));
      }
    }
    writer = redis(PRINCIPAL, PASSWORD);
    administrator = redis(ADMIN, ADMIN_PASSWORD);
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(3072);
    keys = generator.generateKeyPair();
  }

  @BeforeEach
  void openAdministrator() {
    adminConnection = administrator.connect(ByteArrayCodec.INSTANCE);
    admin = adminConnection.sync();
    assertThat(admin.aclWhoami()).isEqualTo(ADMIN);
  }

  @AfterEach
  void disposeExactOwnedResources() throws Exception {
    try {
      for (String key : ownedKeys) admin.del(ascii(key));
      if (schema != null) {
        assertThat(schema).matches("gs_context_[0-9a-f]{32}");
        try (var connection =
                DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            var statement = connection.createStatement()) {
          statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
        }
      }
    } finally {
      if (adminConnection != null) adminConnection.close();
    }
  }

  @AfterAll
  static void stopOwnedPhysicalFixtures() {
    for (var client : new RedisClient[] {writer, administrator, bootstrap})
      if (client != null) client.shutdown(Duration.ZERO, Duration.ofSeconds(2));
    if (POSTGRES.isRunning()) POSTGRES.stop();
    if (REPLICA.isRunning()) REPLICA.stop();
    if (PRIMARY.isRunning()) PRIMARY.stop();
    NETWORK.close();
  }

  @Test
  void exactInstallAndRetryUsePhysicalAcknowledgementsIndependentReadbackAndNoSecretOrExpiry()
      throws Exception {
    var original = coordinates();
    seed(original);
    var result = validatedResult(original, UUID.randomUUID());
    var qualification = new ControlledAuthority();
    var provider = new TracedProvider(writer);
    // A positive durability proof allows replica fsync under shared-runner load.
    // Insufficient-acknowledgement cases keep their separate short failure deadline.
    var client =
        client(provider, qualification, new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var installed = InitialGameplayLoginContextState.installed(original, result);
    provider.expectedReadback = installed.encode();
    var firstInstall = client.install(original, result);
    System.out.println("Initial LOGIN context install observations: " + provider.traces);
    assertThat(firstInstall)
        .as("first physical install observations: %s", provider.traces)
        .isPresent();
    assertThat(firstInstall.orElseThrow().encode()).containsExactly(installed.encode());
    byte[] payload = admin.get(key(original));
    assertThat(payload).containsExactly(installed.encode());
    assertThat(containsSequence(payload, result.compactJwtBytes()))
        .as("compact private token excluded from live payload")
        .isFalse();
    assertThat(containsSequence(payload, ascii("fixture-transient-secret")))
        .as("credential excluded from live payload")
        .isFalse();
    assertThat(admin.pexpiretime(key(original))).isEqualTo(-1L);
    var exactRetry = client.install(original, result);
    System.out.println("Initial LOGIN context retry observations: " + provider.traces);
    assertThat(exactRetry).as("exact physical retry observations: %s", provider.traces).isPresent();
    assertThat(exactRetry.orElseThrow().encode()).containsExactly(installed.encode());
    assertThat(admin.get(key(original))).containsExactly(payload);
    assertThat(provider.traces).hasSize(4);
    assertThat(provider.traces.get(0))
        .containsSubsequence("aclWhoami", "evalsha", "WAITAOF", "close");
    assertThat(provider.traces.get(1))
        .containsSubsequence("aclWhoami", "get", "close")
        .doesNotContain("evalsha", "WAITAOF");
    assertThat(qualification.active).isFalse();
  }

  @Test
  void createPendingIsCreateOnlyAndUsesPhysicalAcknowledgementAndIndependentReadback()
      throws Exception {
    var original = coordinates();
    own(original);
    var provider = new TracedProvider(writer);
    var client =
        client(
            provider,
            new ControlledAuthority(),
            new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var expected = InitialGameplayLoginContextState.pending(original);

    var createdPending = client.createPending(original);
    assertThat(createdPending).as("physical create observations: %s", provider.traces).isPresent();
    assertThat(createdPending.orElseThrow().encode()).containsExactly(expected.encode());
    byte[] created = admin.get(key(original));
    assertThat(created).containsExactly(expected.encode());
    assertThat(admin.pexpiretime(key(original))).isEqualTo(-1L);

    assertThat(client.createPending(original)).isEmpty();
    assertThat(admin.get(key(original))).containsExactly(created);
    assertThat(provider.traces.get(0))
        .containsSubsequence("aclWhoami", "evalsha", "WAITAOF", "close");
    assertThat(provider.traces.get(1)).containsSubsequence("aclWhoami", "get", "close");
  }

  @Test
  void createPendingNeverAdoptsOrOverwritesAnExistingExpiringPhysicalValue() throws Exception {
    var original = coordinates();
    own(original);
    byte[] malformed = ascii("{existing-unqualified-value}");
    admin.set(key(original), malformed);
    admin.pexpire(key(original), 60_000);
    long originalExpiry = admin.pexpiretime(key(original));

    assertThat(
            client(new TracedProvider(writer), new ControlledAuthority(), 1)
                .createPending(original))
        .isEmpty();

    assertThat(admin.get(key(original))).containsExactly(malformed);
    assertThat(admin.pexpiretime(key(original))).isPositive().isEqualTo(originalExpiry);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "malformed",
        "mismatch",
        "absent",
        "newer-attempt",
        "closed",
        "expiry",
        "different-installed-evidence"
      })
  void compareOnlyInstallLeavesMalformedAbsentReplacedClosedAndNewerOriginalsUntouched(
      String condition) throws Exception {
    var original = coordinates();
    own(original);
    byte[] before = null;
    if (condition.equals("malformed")) before = ascii("{bad-record}");
    else if (condition.equals("mismatch"))
      before =
          InitialGameplayLoginContextState.pending(
                  new InitialGameplayLoginAttemptCoordinates(
                      UUID.randomUUID(), original.callerContextId(), 7))
              .encode();
    else if (condition.equals("newer-attempt"))
      before =
          InitialGameplayLoginContextState.pending(
                  new InitialGameplayLoginAttemptCoordinates(
                      original.requestId(), original.callerContextId(), 8))
              .encode();
    else if (condition.equals("closed"))
      before = InitialGameplayLoginContextState.closed(original).encode();
    else if (condition.equals("expiry"))
      before = InitialGameplayLoginContextState.pending(original).encode();
    else if (condition.equals("different-installed-evidence"))
      before =
          InitialGameplayLoginContextState.installed(
                  original, validatedResult(original, UUID.randomUUID()))
              .encode();
    if (before != null) admin.set(key(original), before);
    if (condition.equals("expiry")) admin.pexpire(key(original), 60_000);
    assertThat(
            client(new TracedProvider(writer), new ControlledAuthority(), 1)
                .install(original, validatedResult(original, UUID.randomUUID())))
        .isEmpty();
    if (before == null) assertThat(admin.get(key(original))).isNull();
    else assertThat(admin.get(key(original))).containsExactly(before);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"unavailable", "scope", "binding", "fence", "withdrawn", "wrong-identity"})
  void qualificationAndWrongAclIdentityDenyBeforeMutation(String condition) throws Exception {
    var original = coordinates();
    seed(original);
    var authority = new ControlledAuthority();
    authority.condition = condition;
    var provider = new TracedProvider(condition.equals("wrong-identity") ? administrator : writer);
    var result = validatedResult(original, UUID.randomUUID());
    assertThat(client(provider, authority, 1).install(original, result)).isEmpty();
    assertThat(admin.get(key(original)))
        .containsExactly(InitialGameplayLoginContextState.pending(original).encode());
    assertThat(provider.traces.stream().flatMap(List::stream).toList())
        .doesNotContain("evalsha", "WAITAOF");
  }

  @ParameterizedTest
  @ValueSource(strings = {"lost-ack", "insufficient-replicas", "readback", "withdraw-after-ack"})
  void physicalUncertainClosureHoldsJournalAndNeverDispatchesAccount(String fault)
      throws Exception {
    var original = coordinates();
    seed(original);
    var authority = new ControlledAuthority();
    var provider = new TracedProvider(writer);
    provider.fault = fault;
    provider.afterAck =
        () -> {
          if (fault.equals("withdraw-after-ack")) authority.current = false;
        };
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var owner =
        cleanup(
            client(provider, authority, fault.equals("insufficient-replicas") ? 2 : 1), account);
    owner.reserve(original);
    var observation = owner.abandonAndRetire(original);
    assertThat(observation.status()).isEqualTo(InitialGameplayLoginCleanupOwner.Status.HELD);
    verify(account, never()).retireInitialGameplayLogin(any());
    // Actual EVALSHA has executed even though no qualified completion reached the owner.
    assertThat(admin.get(key(original)))
        .containsExactly(InitialGameplayLoginContextState.closed(original).encode());
    assertThat(provider.traces.stream().flatMap(List::stream).toList())
        .contains("evalsha", "WAITAOF");
    assertThat(authority.active).isFalse();
  }

  @Test
  void physicallyDroppedWaitAofNetworkResponseHoldsCleanupWithoutAccountDispatch()
      throws Exception {
    var original = coordinates();
    seed(original);
    var policy = new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 500);
    try (var wire = new AckResponseDropper(PRIMARY.getMappedPort(PORT), policy)) {
      var uri =
          RedisURI.Builder.redis("127.0.0.1", wire.port())
              .withAuthentication(PRINCIPAL, PASSWORD)
              .build();
      uri.setTimeout(Duration.ofSeconds(2));
      var interruptedClient = PinnedRedisClient.create(uri);
      interruptedClient.setOptions(
          ClientOptions.builder()
              .autoReconnect(false)
              .protocolVersion(ProtocolVersion.RESP2)
              .build());
      try {
        var account = mock(CanonicalGameplayLoginAccountClient.class);
        var authority = new ControlledAuthority();
        var owner =
            cleanup(client(new TracedProvider(interruptedClient), authority, policy), account);
        owner.reserve(original);
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        do {
          // Insufficient replies remain real HELD outcomes; retry only this original closure.
          assertThat(owner.abandonAndRetire(original).status())
              .isEqualTo(InitialGameplayLoginCleanupOwner.Status.HELD);
          verify(account, never()).retireInitialGameplayLogin(any());
          assertThat(authority.active).isFalse();
        } while (wire.dropped.getCount() != 0 && System.nanoTime() < deadline);
        assertThat(wire.dropped.getCount())
            .as(
                "sufficient WAITAOF response dropped on physical loopback socket; last response: %s",
                wire.lastWaitAofResponse.get())
            .isZero();
        var acknowledged = Optional.ofNullable(wire.acknowledgedBeforeDrop.get()).orElseThrow();
        assertThat(acknowledged.satisfies(policy))
            .as("actual local and replica AOF response was sufficient before network loss")
            .isTrue();
        verify(account, never()).retireInitialGameplayLogin(any());
        assertThat(admin.get(key(original)))
            .containsExactly(InitialGameplayLoginContextState.closed(original).encode());
        assertThat(authority.active).isFalse();
      } finally {
        interruptedClient.shutdown(Duration.ZERO, Duration.ofSeconds(2));
      }
    }
  }

  @Test
  void delayedPhysicalInstallCannotRehydrateOriginalAfterAcknowledgedClosure() throws Exception {
    var original = coordinates();
    seed(original);
    var delayed = new TracedProvider(writer);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    delayed.beforeEval =
        () -> {
          entered.countDown();
          try {
            if (!release.await(10, TimeUnit.SECONDS))
              throw new IllegalStateException("Controlled EVALSHA gate timed out");
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Controlled EVALSHA gate interrupted");
          }
        };
    var result = validatedResult(original, UUID.randomUUID());
    try (var executor = Executors.newSingleThreadExecutor()) {
      var pending =
          executor.submit(
              () -> client(delayed, new ControlledAuthority(), 1).install(original, result));
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        var closing = new TracedProvider(writer);
        // This positive closure proof allows replica fsync under shared-runner load.
        // The separately tested insufficient-acknowledgement paths retain their short deadline.
        var closure =
            new InitialGameplayLoginRedisAttemptClosure(
                client(
                    closing,
                    new ControlledAuthority(),
                    new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000)));
        assertThat(closure.withAcknowledgedClosure(original, receipt -> receipt.coordinates()))
            .as(
                "physical closure observations before releasing delayed install: %s",
                closing.traces)
            .contains(original);
      } finally {
        release.countDown();
      }
      assertThat(pending.get(10, TimeUnit.SECONDS)).isEmpty();
      assertThat(admin.get(key(original)))
          .containsExactly(InitialGameplayLoginContextState.closed(original).encode());
      assertThat(delayed.traces.stream().flatMap(List::stream).toList()).contains("evalsha");
    }
  }

  @Test
  void actualJournalCleanupRetiresOnlyInsideExactCurrentExclusionAndOldReceiptCannotQualifyRetry()
      throws Exception {
    var original = coordinates();
    seed(original);
    var unrelated = coordinates();
    seed(unrelated);
    byte[] untouched = admin.get(key(unrelated));
    var authority = new ControlledAuthority();
    var provider = new TracedProvider(writer);
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var receipt =
        new InitialGameplayLoginDisposalResult(
            original.requestId(),
            original.callerContextId(),
            UUID.randomUUID(),
            Disposition.RETIRED,
            ProofKind.PHYSICAL_TOKEN_DENIAL);
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(invocation -> {
          assertThat(authority.active).isTrue();
          assertThat(authority.current).isTrue();
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          assertThat(admin.get(key(original)))
              .containsExactly(InitialGameplayLoginContextState.closed(original).encode());
          assertThat(provider.traces).hasSize(2);
          assertThat(provider.traces.get(0)).contains("WAITAOF");
          assertThat(provider.traces.get(1)).contains("get");
          assertThat(
                  invocation
                      .getArgument(
                          0,
                          net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.class)
                      .getCallerContextId())
              .isEqualTo(original.callerContextId().toString());
          return receipt;
        });
    // This positive closure proof allows replica fsync under shared-runner load.
    // Insufficient-acknowledgement cases retain their separate short failure deadline.
    var owner =
        cleanup(
            client(provider, authority, new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000)),
            account);
    owner.reserve(original);
    assertThat(owner.abandonAndRetire(original).status())
        .as("physical cleanup closure observations: %s", provider.traces)
        .isEqualTo(InitialGameplayLoginCleanupOwner.Status.ACCOUNT_RETIRED);
    assertThat(authority.active).isFalse();
    authority.condition = "unavailable";
    var retry = owner.abandonAndRetire(original);
    assertThat(retry.status()).isEqualTo(InitialGameplayLoginCleanupOwner.Status.HELD);
    assertThat(retry.priorRetainedReceipt()).contains(receipt);
    verify(account).retireInitialGameplayLogin(any());
    assertThat(admin.get(key(unrelated))).containsExactly(untouched);
  }

  @Test
  void aThousandRefusedLoginsLeaveNoContextOnceAccountFinishedThem() throws Exception {
    int logins = 1_000;
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    when(account.authenticate(any(AuthenticateRequest.class), any()))
        .thenThrow(new IllegalStateException("Controlled refusal"));
    var guardExpired = new AtomicBoolean();
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(invocation -> {
          var request = invocation.getArgument(0, RetireInitialGameplayLoginRequest.class);
          var requestId = UUID.fromString(request.getRequestId());
          boolean expired = guardExpired.get();
          return new InitialGameplayLoginDisposalResult(
              requestId,
              UUID.fromString(request.getCallerContextId()),
              requestId,
              expired ? Disposition.EXPIRED : Disposition.PENDING,
              expired ? ProofKind.GUARD_WINDOW_ELAPSED : ProofKind.NONE);
        });
    var contexts =
        client(
            new TracedProvider(writer),
            new ControlledAuthority(),
            new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var cleanup = cleanup(contexts, account);
    var owner = new InitialGameplayLoginOwner(contexts, cleanup, account);
    int before = admin.keys(CONTEXT_KEYS).size();
    for (int login = 0; login < logins; login++) {
      try (var outcome =
          owner.receive(
              new InitialGameplayLoginCredentialPresentation(
                  "player@example.test", "203.0.113.10", "wrong".toCharArray()))) {
        assertThat(outcome.status())
            .isEqualTo(InitialGameplayLoginOwner.Status.CLEANUP_ACCOUNT_PENDING);
      }
    }
    var kept = admin.keys(CONTEXT_KEYS);
    kept.forEach(key -> ownedKeys.add(new String(key, StandardCharsets.US_ASCII)));
    assertThat(kept).hasSize(before + logins);

    guardExpired.set(true);
    var sql = DSL.using(journalDataSource, SQLDialect.POSTGRES);
    // One sweep stops after a few seconds, also halfway through a login. That login and the rest of
    // its page then wait a minute, which this skips; the next sweep carries on with them.
    for (int sweep = 0; sweep < 60 && admin.keys(CONTEXT_KEYS).size() > before; sweep++) {
      sql.execute(
          "UPDATE game_session_initial_gameplay_login_journal SET next_try_at = clock_timestamp()");
      cleanup.resumeUnfinished();
    }
    assertThat(admin.keys(CONTEXT_KEYS)).hasSize(before);
  }

  @Test
  void ownerComposesDurableOriginalWithPhysicalPendingAndExactNonAdmittingInstall()
      throws Exception {
    var authority = new ControlledAuthority();
    var provider = new TracedProvider(writer);
    // This successful replica-AOF composition allows fsync under shared-runner load.
    // Short acknowledgement deadlines remain covered by the uncertain-closure cases.
    var contexts =
        client(provider, authority, new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(contexts, account);
    var owner = new InitialGameplayLoginOwner(contexts, cleanup, account);
    var secret = "fixture-transient-secret".toCharArray();
    var credentials =
        new InitialGameplayLoginCredentialPresentation(
            "player@example.test", "203.0.113.10", secret);
    var resultRef = new AtomicReference<CanonicalGameplayLoginResult>();
    var requestRef = new AtomicReference<AuthenticateRequest>();
    var reservationRef = new AtomicReference<InitialGameplayLoginAttemptCoordinates>();
    var beforeFirstMutation = new AtomicBoolean(true);
    provider.beforeEval =
        () -> {
          if (beforeFirstMutation.compareAndSet(true, false)) {
            var reserved = journal.readRetainedPage(Optional.empty(), 5);
            assertThat(reserved).hasSize(1);
            var original = reserved.get(0).coordinates();
            reservationRef.set(original);
            assertThat(original.expectedAttemptFence()).isEqualTo(1L);
            assertThat(admin.get(key(original))).isNull();
            assertThat(reserved.get(0).abandoned()).isFalse();
            assertThat(reserved.get(0).verifiedWitness()).isEmpty();
          }
        };
    when(account.authenticate(any(AuthenticateRequest.class), any()))
        .thenAnswer(invocation -> {
          var request = invocation.getArgument(0, AuthenticateRequest.class);
          var original = coordinates(request);
          requestRef.set(request);
          assertThat(original).isEqualTo(reservationRef.get());
          assertThat(original.expectedAttemptFence()).isEqualTo(1L);
          assertThat(original.requestId().version()).isEqualTo(4);
          assertThat(original.callerContextId().version()).isEqualTo(4);
          assertThat(original.requestId()).isNotEqualTo(original.callerContextId());
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          assertThat(provider.traces).hasSize(2);
          assertThat(provider.traces.get(0)).containsSubsequence("evalsha", "WAITAOF", "close");
          assertThat(provider.traces.get(1)).containsSubsequence("get", "close");
          assertThat(admin.get(key(original)))
              .containsExactly(InitialGameplayLoginContextState.pending(original).encode());
          var committed = journal.readCommitted(original).orElseThrow();
          assertThat(committed.abandoned()).isFalse();
          assertThat(committed.verifiedWitness()).isEmpty();
          assertThat(committed.frozenRetirementRequest()).isEmpty();
          var result = validatedResult(request, UUID.randomUUID());
          resultRef.set(result);
          return result;
        });

    var outcome = owner.receive(credentials);
    var original = outcome.coordinates();
    ownedKeys.add(InitialGameplayLoginContextRedisKeys.contextKey(original.callerContextId()));

    assertThat(outcome.status())
        .as("original LOGIN physical observations: %s", provider.traces)
        .isEqualTo(InitialGameplayLoginOwner.Status.INSTALLED_NON_ADMITTING);
    assertThat(original.expectedAttemptFence()).isEqualTo(1L);
    assertThat(original.requestId().version()).isEqualTo(4);
    assertThat(original.callerContextId().version()).isEqualTo(4);
    assertThat(original.requestId()).isNotEqualTo(original.callerContextId());
    assertThat(original).isEqualTo(reservationRef.get());
    assertThat(requestRef.get().getRequestId()).isEqualTo(original.requestId().toString());
    assertThat(requestRef.get().getSourceContext().getCallerContextId())
        .isEqualTo(original.callerContextId().toString());
    assertThat(secret).containsOnly('\0');

    var privateResult = outcome.takePrivateResult().orElseThrow();
    try {
      assertThat(privateResult).isSameAs(resultRef.get());
      byte[] installed =
          InitialGameplayLoginContextState.installed(original, privateResult).encode();
      byte[] persisted = admin.get(key(original));
      assertThat(persisted).containsExactly(installed);
      assertThat(containsSequence(persisted, privateResult.compactJwtBytes())).isFalse();
      assertThat(containsSequence(persisted, ascii("fixture-transient-secret"))).isFalse();
      assertThat(admin.pexpiretime(key(original))).isEqualTo(-1L);
      assertThat(provider.traces).hasSize(4);
      assertThat(provider.traces.get(2)).containsSubsequence("evalsha", "WAITAOF", "close");
      assertThat(provider.traces.get(3)).containsSubsequence("get", "close");
      var committed = journal.readCommitted(original).orElseThrow();
      assertThat(committed.abandoned()).isFalse();
      assertThat(committed.verifiedWitness()).contains(witness(privateResult));
      assertThat(committed.frozenRetirementRequest()).isEmpty();
      verify(account, never()).retireInitialGameplayLogin(any());
      assertThat(authority.active).isFalse();
    } finally {
      outcome.close();
      privateResult.close();
    }
  }

  @Test
  void fullBatchContinuesAndShortBatchLeavesNewArrivalsUntilTheNextSweep() {
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(sweepContexts(new TracedProvider(writer)), account);
    seedDueAbandonments(65);
    var calls = new AtomicInteger();
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(invocation -> {
          var original =
              coordinates(invocation.getArgument(0, RetireInitialGameplayLoginRequest.class));
          // A new arrival during the second, short batch must not extend this run.
          if (calls.incrementAndGet() == 65) seedDueAbandonments(1);
          return new InitialGameplayLoginDisposalResult(
              original.requestId(),
              original.callerContextId(),
              UUID.randomUUID(),
              Disposition.PENDING,
              ProofKind.NONE);
        });

    // Drive the monotonic clock independently of physical AOF and PostgreSQL latency.
    var ticker = mock(Deadline.Ticker.class);
    assertThat(drain(cleanup, Deadline.after(5, TimeUnit.SECONDS, ticker))).isEqualTo(65);
    assertThat(calls.get()).isEqualTo(65);
    assertThat(journal.claimDueAbandonments(64)).hasSize(1);
  }

  @Test
  void sweepDeadlineDuringRedisAcknowledgementStopsAccountAndTheRestOfThePage() {
    var provider = new TracedProvider(writer);
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(sweepContexts(provider), account);
    seedDueAbandonments(3);
    var ticker = mock(Deadline.Ticker.class);
    var deadline = Deadline.after(5, TimeUnit.SECONDS, ticker);
    provider.afterAck = () -> when(ticker.nanoTime()).thenReturn(TimeUnit.SECONDS.toNanos(5));

    assertThat(drain(cleanup, deadline)).isOne();
    assertThat(deadline.isExpired()).isTrue();
    assertThat(provider.traces).hasSize(2);
    verify(account, never()).retireInitialGameplayLogin(any());
    assertThat(journal.claimDueAbandonments(64)).isEmpty();
  }

  @Test
  void unavailableAccountStopsAtTheFirstUnansweredCall() {
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(sweepContexts(new TracedProvider(writer)), account);
    seedDueAbandonments(65);
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(invocation -> {
          assertThat(Context.current().getDeadline().timeRemaining(TimeUnit.NANOSECONDS))
              .isPositive()
              .isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(5));
          throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
        });

    var caller = Context.current();
    assertThat(cleanup.resumeUnfinished()).isOne();
    assertThat(Context.current()).isSameAs(caller);
    verify(account).retireInitialGameplayLogin(any());
    // The 63 unattempted rows are immediately available alongside the one outside the page.
    assertThat(journal.claimDueAbandonments(64)).hasSize(64);
  }

  @Test
  void anUnansweredOriginalCannotRepeatedlyBlockAnotherDueRetirement() {
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(sweepContexts(new TracedProvider(writer)), account);
    seedDueAbandonments(2);
    var dsl = DSL.using(journalDataSource, SQLDialect.POSTGRES);
    String table = "game_session_initial_gameplay_login_journal";
    var originals =
        dsl.fetch("SELECT request_id FROM " + table + " ORDER BY next_try_at, request_id")
            .getValues(0, UUID.class);
    var failing = originals.getFirst();
    var healthy = originals.getLast();
    var calls = new ArrayList<UUID>();
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(invocation -> {
          var original =
              coordinates(invocation.getArgument(0, RetireInitialGameplayLoginRequest.class));
          calls.add(original.requestId());
          if (original.requestId().equals(failing))
            throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
          return new InitialGameplayLoginDisposalResult(
              original.requestId(),
              original.callerContextId(),
              UUID.randomUUID(),
              Disposition.NO_TOKEN,
              ProofKind.NO_ISSUANCE_BINDING);
        });

    var ticker = mock(Deadline.Ticker.class);
    assertThat(drain(cleanup, Deadline.after(5, TimeUnit.SECONDS, ticker))).isOne();
    assertThat(calls).containsExactly(failing);
    assertThat(
            dsl.fetch("SELECT request_id FROM " + table + " WHERE next_try_at <= now()")
                .getValues(0, UUID.class))
        .containsExactly(healthy);

    // Let both come due without changing their relative order.
    assertThat(
            dsl.execute(
                "UPDATE " + table + " SET next_try_at = next_try_at - interval '2 minutes'"))
        .isEqualTo(2);
    assertThat(drain(cleanup, Deadline.after(5, TimeUnit.SECONDS, ticker))).isOne();
    assertThat(calls).containsExactly(failing, healthy, failing);
    assertThat(
            dsl.fetch(
                    "SELECT request_id FROM " + table + " WHERE disposal_disposition = 'NO_TOKEN'")
                .getValues(0, UUID.class))
        .containsExactly(healthy);
    assertThat(journal.claimDueAbandonments(64)).isEmpty();
  }

  private static int drain(InitialGameplayLoginCleanupOwner cleanup, Deadline deadline) {
    try (var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())) {
      return cleanup.drain(deadline, timer);
    }
  }

  private static InitialGameplayLoginContextRedisClient sweepContexts(TracedProvider provider) {
    return client(
        provider,
        new ControlledAuthority(),
        new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
  }

  private void seedDueAbandonments(int count) {
    var dsl = DSL.using(journalDataSource, SQLDialect.POSTGRES);
    String table = "game_session_initial_gameplay_login_journal";
    var rows =
        dsl.fetch(
            "INSERT INTO "
                + table
                + " (request_id, caller_context_id, expected_attempt_fence)"
                + " SELECT gen_random_uuid(), gen_random_uuid(), 1 FROM generate_series(1, ?)"
                + " RETURNING request_id, caller_context_id",
            count);
    for (var row : rows) {
      seed(
          new InitialGameplayLoginAttemptCoordinates(
              row.get(0, UUID.class), row.get(1, UUID.class), 1));
    }
    dsl.execute("UPDATE " + table + " SET abandoned=true, abandoned_at=now() WHERE NOT abandoned");
    assertThat(
            dsl.execute(
                "UPDATE "
                    + table
                    + " SET next_try_at=now() WHERE retirement_request_bytes IS NULL"))
        .isEqualTo(count);
  }

  @Test
  void refusalDefersTheExactRetryAndTheForgottenContextRejectsLateInstallationAfterCleanup()
      throws Exception {
    var contexts =
        client(
            new TracedProvider(writer),
            new ControlledAuthority(),
            new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(contexts, account);
    var owner = new InitialGameplayLoginOwner(contexts, cleanup, account);
    var operation = UUID.randomUUID();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    when(account.authenticate(any(AuthenticateRequest.class), any()))
        .thenThrow(io.grpc.Status.UNAUTHENTICATED.asRuntimeException());
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(invocation -> {
          var request =
              invocation.getArgument(
                  0, net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.class);
          var original = coordinates(request);
          assertThat(request.hasTokenWitness()).isFalse();
          boolean initial = calls.incrementAndGet() == 1;
          return new InitialGameplayLoginDisposalResult(
              original.requestId(),
              original.callerContextId(),
              operation,
              initial ? Disposition.PENDING : Disposition.EXPIRED,
              initial ? ProofKind.NONE : ProofKind.GUARD_WINDOW_ELAPSED);
        });
    try (var result =
        owner.receive(
            new InitialGameplayLoginCredentialPresentation(
                "player@example.test", "203.0.113.10", "incorrect-password".toCharArray()))) {
      var original = result.coordinates();
      ownedKeys.add(InitialGameplayLoginContextRedisKeys.contextKey(original.callerContextId()));
      assertThat(result.status())
          .isEqualTo(InitialGameplayLoginOwner.Status.CLEANUP_ACCOUNT_PENDING);
      assertThat(admin.get(key(original)))
          .containsExactly(InitialGameplayLoginContextState.closed(original).encode());
      var dsl = DSL.using(journalDataSource, SQLDialect.POSTGRES);
      assertThat(
              dsl.fetchSingle(
                      "SELECT next_try_at > now()+interval '5 minutes' FROM game_session_initial_gameplay_login_journal")
                  .get(0, Boolean.class))
          .isTrue();
      owner.resumeUnfinishedCleanup();
      assertThat(calls.get()).isOne();
      try (var late = validatedResult(original, UUID.randomUUID())) {
        assertThat(contexts.install(original, late)).isEmpty();
        dsl.execute("UPDATE game_session_initial_gameplay_login_journal SET next_try_at=now()");
        owner.resumeUnfinishedCleanup();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(
                journal
                    .readCommitted(original)
                    .orElseThrow()
                    .retainedReceipt()
                    .orElseThrow()
                    .disposition())
            .isEqualTo(Disposition.EXPIRED);
        dsl.execute(
            "ALTER TABLE game_session_initial_gameplay_login_journal DISABLE TRIGGER gs_login_retention");
        try {
          dsl.execute(
              "UPDATE game_session_initial_gameplay_login_journal SET finished_at=now()-interval '8 days'");
        } finally {
          dsl.execute(
              "ALTER TABLE game_session_initial_gameplay_login_journal ENABLE TRIGGER gs_login_retention");
        }
        assertThat(
                dsl.fetchSingle("SELECT deleted_count FROM gs_sweep_finished_logins(null,null)")
                    .get(0, Long.class))
            .isOne();
        assertThat(journal.readCommitted(original)).isEmpty();
        assertThat(contexts.install(original, late)).isEmpty();
        assertThat(admin.get(key(original))).isNull();
        owner.resumeUnfinishedCleanup();
        assertThat(calls.get()).isEqualTo(2);
      }
    }
  }

  @Test
  void ownerClosesExactOriginalAndWipesResultWhenCredentialCustodyEndsAfterAccountResponse()
      throws Exception {
    var authority = new ControlledAuthority();
    var provider = new TracedProvider(writer);
    var contexts =
        client(provider, authority, new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(contexts, account);
    var owner = new InitialGameplayLoginOwner(contexts, cleanup, account);
    var secret = "fixture-transient-secret".toCharArray();
    var credentials =
        new InitialGameplayLoginCredentialPresentation(
            "player@example.test", "203.0.113.10", secret);
    var resultRef = new AtomicReference<CanonicalGameplayLoginResult>();
    var retirementRef =
        new AtomicReference<net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest>();
    when(account.authenticate(any(AuthenticateRequest.class), any()))
        .thenAnswer(invocation -> {
          var request = invocation.getArgument(0, AuthenticateRequest.class);
          var original = coordinates(request);
          assertThat(provider.traces).hasSize(2);
          assertThat(admin.get(key(original)))
              .containsExactly(InitialGameplayLoginContextState.pending(original).encode());
          assertThat(journal.readCommitted(original).orElseThrow().verifiedWitness()).isEmpty();
          var result = validatedResult(request, UUID.randomUUID());
          resultRef.set(result);
          credentials.close();
          return result;
        });
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(invocation -> {
          var request =
              invocation.getArgument(
                  0, net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.class);
          var original = coordinates(request);
          retirementRef.set(request);
          assertThat(authority.active).isTrue();
          assertThat(authority.current).isTrue();
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          assertThat(resultRef.get())
              .as(
                  "late-custody scenario requires successful CREATE_PENDING and a returned "
                      + "Authenticate response; provider command trace: %s",
                  provider.traces)
              .isNotNull();
          assertThat(request.hasTokenWitness()).isTrue();
          assertThat(provider.traces).hasSize(4);
          assertThat(provider.traces.get(2)).containsSubsequence("evalsha", "WAITAOF", "close");
          assertThat(provider.traces.get(3)).containsSubsequence("get", "close");
          assertThat(admin.get(key(original)))
              .containsExactly(InitialGameplayLoginContextState.closed(original).encode());
          var beforeAccount = journal.readCommitted(original).orElseThrow();
          assertThat(beforeAccount.abandoned()).isTrue();
          assertThat(beforeAccount.frozenRetirementRequest()).contains(request);
          return new InitialGameplayLoginDisposalResult(
              UUID.fromString(request.getRequestId()),
              UUID.fromString(request.getCallerContextId()),
              UUID.randomUUID(),
              Disposition.PENDING,
              ProofKind.NONE);
        });

    var outcome = owner.receive(credentials);
    var original = outcome.coordinates();
    ownedKeys.add(InitialGameplayLoginContextRedisKeys.contextKey(original.callerContextId()));

    assertThat(outcome.status())
        .isEqualTo(InitialGameplayLoginOwner.Status.CLEANUP_ACCOUNT_PENDING);
    assertThat(outcome.failureCode()).contains("CUSTODY_LOST");
    assertThat(outcome.cleanupStatus())
        .isEqualTo(InitialGameplayLoginCleanupOwner.Status.ACCOUNT_PENDING);
    assertThat(secret).containsOnly('\0');
    assertThatThrownBy(() -> resultRef.get().compactJwtBytes())
        .isInstanceOf(IllegalStateException.class);
    assertThat(admin.get(key(original)))
        .containsExactly(InitialGameplayLoginContextState.closed(original).encode());
    var committed = journal.readCommitted(original).orElseThrow();
    assertThat(committed.abandoned()).isTrue();
    var verifiedWitness = witness(resultRef.get());
    assertThat(committed.verifiedWitness()).contains(verifiedWitness);
    var exactRetirement = InitialGameplayLoginJournalSnapshot.request(original, verifiedWitness);
    assertThat(committed.frozenRetirementRequest()).contains(exactRetirement);
    assertThat(retirementRef.get()).isEqualTo(exactRetirement);
    assertThat(committed.retainedReceipt())
        .hasValueSatisfying(receipt -> {
          assertThat(receipt.disposition()).isEqualTo(Disposition.PENDING);
          assertThat(receipt.proofKind()).isEqualTo(ProofKind.NONE);
        });
    assertThat(provider.traces).hasSize(4);
    assertThat(outcome.takePrivateResult()).isEmpty();
    verify(account).authenticate(any(AuthenticateRequest.class), any());
    verify(account).retireInitialGameplayLogin(any());
    assertThat(authority.active).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"replaced", "newer-attempt"})
  void originalClosureCannotTouchReplacementAndNewContext(String condition) {
    var original = coordinates();
    own(original);
    var replacement =
        new InitialGameplayLoginAttemptCoordinates(
            condition.equals("newer-attempt") ? original.requestId() : UUID.randomUUID(),
            original.callerContextId(),
            condition.equals("newer-attempt") ? 8 : 7);
    byte[] before = InitialGameplayLoginContextState.pending(replacement).encode();
    admin.set(key(original), before);
    var newContext = coordinates();
    seed(newContext);
    var called = new AtomicBoolean();
    var closure =
        new InitialGameplayLoginRedisAttemptClosure(
            client(new TracedProvider(writer), new ControlledAuthority(), 1));
    assertThat(
            closure.withAcknowledgedClosure(
                original,
                ignored -> {
                  called.set(true);
                  return true;
                }))
        .isEmpty();
    assertThat(called).isFalse();
    assertThat(admin.get(key(original))).containsExactly(before);
    assertThat(admin.get(key(newContext)))
        .containsExactly(InitialGameplayLoginContextState.pending(newContext).encode());
  }

  @Test
  void anAbsentOriginalIsClosedAgainstLateWritesAndForgottenOnlyWhileClosed() throws Exception {
    var original = coordinates();
    own(original);
    var client =
        client(
            new TracedProvider(writer),
            new ControlledAuthority(),
            new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var closure = new InitialGameplayLoginRedisAttemptClosure(client);
    byte[] closed = InitialGameplayLoginContextState.closed(original).encode();
    assertThat(closure.withAcknowledgedClosure(original, ignored -> true)).contains(true);
    assertThat(admin.get(key(original))).containsExactly(closed);
    assertThat(client.createPending(original)).isEmpty();
    assertThat(client.install(original, validatedResult(original, UUID.randomUUID()))).isEmpty();
    assertThat(admin.get(key(original))).containsExactly(closed);

    closure.forget(original);
    assertThat(admin.get(key(original))).isNull();
    assertThat(client.install(original, validatedResult(original, UUID.randomUUID()))).isEmpty();
    assertThat(admin.get(key(original))).isNull();

    var open = coordinates();
    seed(open);
    closure.forget(open);
    assertThat(admin.get(key(open)))
        .containsExactly(InitialGameplayLoginContextState.pending(open).encode());
  }

  @Test
  void installedOwnerBorrowsGenuineResultIntoRetainedNonAdmittingLobbyScope() throws Exception {
    var fixture = installedLobbyFixture(() -> {});
    try (var installed = fixture.installed()) {
      var scope = fixture.realms();
      var original = installed.coordinates();
      assertThat(fixture.repository().readCommittedScope(scope).encode())
          .containsExactly(scope.encode());
      assertThat(scope.original()).isEqualTo(original);
      assertThat(scope.evidence()).isEqualTo(fixture.result().evidence());
      assertThat(scope.transport()).isEqualTo(fixture.transport());
      assertThat(admin.get(key(original)))
          .containsExactly(
              InitialGameplayLoginContextState.installed(original, fixture.result()).encode());
      assertThat(journal.readCommitted(original).orElseThrow().verifiedWitness())
          .contains(witness(fixture.result()));
      byte[] token = fixture.result().compactJwtBytes();
      try {
        assertThat(containsSequence(scope.encode(), token)).isFalse();
        assertThat(containsSequence(admin.get(key(original)), token)).isFalse();
        assertThat(new String(scope.encode(), StandardCharsets.UTF_8))
            .doesNotContain("fixture-transient-secret");
      } finally {
        Arrays.fill(token, (byte) 0);
      }
      assertThat(installed.status())
          .isEqualTo(InitialGameplayLoginOwner.Status.INSTALLED_NON_ADMITTING);
    }
    assertThatThrownBy(() -> fixture.result().compactJwtBytes())
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void actualInstalledBorrowExcludesCleanupUntilLobbyReadbackAndRefusesLaterBorrow()
      throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var closing = new CountDownLatch(1);
    var fixture =
        installedLobbyFixture(() -> {
          entered.countDown();
          awaitLobby(release);
        });
    try (var executor = Executors.newFixedThreadPool(2)) {
      var borrowing = executor.submit(fixture::realms);
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        var closed =
            executor.submit(() -> {
              closing.countDown();
              fixture.installed().close();
            });
        assertThat(closing.await(10, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> closed.get(100, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
        release.countDown();
        var scope = borrowing.get(15, TimeUnit.SECONDS);
        closed.get(15, TimeUnit.SECONDS);
        assertThat(fixture.repository().readCommittedScope(scope).encode())
            .containsExactly(scope.encode());
        assertThat(
                journal.readCommitted(fixture.installed().coordinates()).orElseThrow().abandoned())
            .isTrue();
        assertThat(admin.get(key(fixture.installed().coordinates())))
            .containsExactly(
                InitialGameplayLoginContextState.closed(fixture.installed().coordinates())
                    .encode());
        assertThat(
                journal
                    .readCommitted(fixture.installed().coordinates())
                    .orElseThrow()
                    .frozenRetirementRequest())
            .contains(
                InitialGameplayLoginJournalSnapshot.request(
                    fixture.installed().coordinates(), witness(fixture.result())));
        assertThat(fixture.installed().custodyLossCleanup()).isPresent();
        assertThatThrownBy(fixture::realms).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.result().compactJwtBytes())
            .isInstanceOf(IllegalStateException.class);
        verify(fixture.lobbyAccount()).issueDirectTextConnectScope(any(), any());
      } finally {
        release.countDown();
      }
    } finally {
      fixture.installed().close();
    }
  }

  @Test
  void sqlRowThenResultReadProgressesWhileBorrowWaitsForRowAndCloseDrains() throws Exception {
    var fixture = installedLobbyFixture(() -> {});
    var scope = fixture.realms();
    var rowLocked = new CountDownLatch(1);
    var borrowEntered = new CountDownLatch(1);
    var readResult = new CountDownLatch(1);
    var closing = new CountDownLatch(1);
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(journalDataSource));
    transaction.setIsolationLevel(
        org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    try (var executor = Executors.newFixedThreadPool(3)) {
      var rowOwner =
          executor.submit(() ->
              transaction.execute(status -> {
                fixture
                    .repository()
                    .verifyOriginal(fixture.installed().coordinates(), fixture.result());
                rowLocked.countDown();
                awaitLobby(readResult);
                // This is the actual repository ordering: original SQL row, then live
                // result bytes.
                scope.requireCurrent(
                    fixture.installed().coordinates(),
                    fixture.result(),
                    fixture.transport(),
                    CLOCK);
                // Neither drain waiting nor cleanup may hold the Outcome monitor across SQL
                // work.
                assertThat(fixture.installed().custodyLossCleanup()).isEmpty();
                return true;
              }));
      try {
        boolean locked = rowLocked.await(10, TimeUnit.SECONDS);
        if (!locked) rowOwner.get(1, TimeUnit.SECONDS); // Surface an early owner failure.
        assertThat(locked).isTrue();
        var borrowing =
            executor.submit(() ->
                fixture
                    .installed()
                    .withOwnedPrivateResult(result -> {
                      assertThat(result).isSameAs(fixture.result());
                      borrowEntered.countDown();
                      return transaction.execute(status -> {
                        DSL.using(
                                new TransactionAwareDataSourceProxy(journalDataSource),
                                SQLDialect.POSTGRES)
                            .execute("SET LOCAL lock_timeout = '5s'");
                        return fixture
                            .repository()
                            .current(
                                fixture.installed().coordinates(),
                                result,
                                fixture.transport(),
                                CLOCK);
                      });
                    }));
        assertThat(borrowEntered.await(10, TimeUnit.SECONDS)).isTrue();
        var closed =
            executor.submit(() -> {
              closing.countDown();
              fixture.installed().close();
            });
        assertThat(closing.await(10, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> closed.get(100, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
        readResult.countDown();
        assertThat(rowOwner.get(15, TimeUnit.SECONDS)).isTrue();
        assertThat(borrowing.get(15, TimeUnit.SECONDS).encode()).containsExactly(scope.encode());
        closed.get(15, TimeUnit.SECONDS);
        assertThat(
                journal.readCommitted(fixture.installed().coordinates()).orElseThrow().abandoned())
            .isTrue();
      } finally {
        readResult.countDown();
      }
    } finally {
      fixture.installed().close();
    }
  }

  /**
   * Actual LOGIN installation and lobby storage, with controlled Account, routing and transport.
   */
  private LobbyFixture installedLobbyFixture(Runnable duringScopeCall) throws Exception {
    var contexts =
        client(
            new TracedProvider(writer),
            new ControlledAuthority(),
            new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 3_000));
    var account = mock(CanonicalGameplayLoginAccountClient.class);
    var cleanup = cleanup(contexts, account);
    var result = new AtomicReference<CanonicalGameplayLoginResult>();
    when(account.retireInitialGameplayLogin(any()))
        .thenAnswer(call -> {
          var request =
              call.getArgument(
                  0, net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest.class);
          return new InitialGameplayLoginDisposalResult(
              UUID.fromString(request.getRequestId()),
              UUID.fromString(request.getCallerContextId()),
              UUID.randomUUID(),
              Disposition.PENDING,
              ProofKind.NONE);
        });
    when(account.authenticate(any(AuthenticateRequest.class), any()))
        .thenAnswer(call -> {
          var value =
              validatedResult(call.getArgument(0, AuthenticateRequest.class), UUID.randomUUID());
          result.set(value);
          return value;
        });
    var installed =
        new InitialGameplayLoginOwner(contexts, cleanup, account)
            .receive(
                new InitialGameplayLoginCredentialPresentation(
                    "player@example.test",
                    "203.0.113.10",
                    "fixture-transient-secret".toCharArray()));
    ownedKeys.add(
        InitialGameplayLoginContextRedisKeys.contextKey(installed.coordinates().callerContextId()));
    assertThat(installed.status())
        .isEqualTo(InitialGameplayLoginOwner.Status.INSTALLED_NON_ADMITTING);
    var target = lobbyTarget();
    var routes = mock(CanonicalPlayerRouteReadService.class);
    when(routes.readVisiblePublicProductionTargets()).thenReturn(List.of(target));
    when(routes.readCurrentTarget(target)).thenReturn(target);
    var world =
        new WorldView(
            target.worldSlug(),
            target.worldDisplayName(),
            List.of(
                new RealmView(
                    target.realmSlug(),
                    target.realmDisplayName(),
                    target.gameSessionTenantId(),
                    target.gameInstanceId(),
                    target.pointerVersion(),
                    true,
                    true,
                    false,
                    target.playableStateScope(),
                    target.characterCreationPolicy(),
                    target.catalogRevision(),
                    target.realmId(),
                    target.playableStateNamespaceId())));
    var selection =
        new DirectTextWorldSelectionService(
            GameplayWorldCatalog.forWorldSupplier(() -> List.of(world)), routes, CLOCK);
    var repository =
        new DirectTextAuthenticatedLobbyRepository(
            DSL.using(new TransactionAwareDataSourceProxy(journalDataSource), SQLDialect.POSTGRES));
    var lobbyAccount = mock(AccountClient.class);
    when(lobbyAccount.issueDirectTextConnectScope(any(), any()))
        .thenAnswer(call -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          duringScopeCall.run();
          return IssueDirectTextConnectScopeResponse.newBuilder()
              .setConnectScopeId("controlled-scope")
              .setEvaluatedAt(CLOCK.instant().minusSeconds(1).toString())
              .setConnectScopeExpiresAt(CLOCK.instant().plusSeconds(60).toString())
              .build();
        });
    return new LobbyFixture(
        installed,
        result.get(),
        new ObservedDirectTextTransport("00042", UUID.randomUUID()),
        new DirectTextAuthenticatedLobbyOwner(
            repository,
            selection,
            lobbyAccount,
            new DataSourceTransactionManager(journalDataSource),
            CLOCK),
        repository,
        selection,
        lobbyAccount);
  }

  /**
   * Transport is deliberately controlled; this fixture is not an authenticated ingress producer.
   */
  private record LobbyFixture(
      InitialGameplayLoginOwner.Outcome installed,
      CanonicalGameplayLoginResult result,
      ObservedDirectTextTransport transport,
      DirectTextAuthenticatedLobbyOwner lobby,
      DirectTextAuthenticatedLobbyRepository repository,
      DirectTextWorldSelectionService selection,
      AccountClient lobbyAccount) {
    DirectTextAuthenticatedLobbyScope realms() {
      return installed.withOwnedPrivateResult(borrowed -> {
        assertThat(borrowed).isSameAs(result);
        var custody =
            new DirectTextAuthenticatedLobbyCustody() {
              @Override
              public <T> T withCurrent(
                  InitialGameplayLoginAttemptCoordinates original,
                  CanonicalGameplayLoginResult candidate,
                  Function<ObservedDirectTextTransport, T> action) {
                assertThat(original).isEqualTo(installed.coordinates());
                assertThat(candidate).isSameAs(borrowed);
                return action.apply(transport);
              }
            };
        return lobby.realms(
            installed.coordinates(), borrowed, custody, selection.browse().orElseThrow(), "1");
      });
    }
  }

  private static void awaitLobby(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("Controlled lobby gate timed out");
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Controlled lobby gate interrupted", failure);
    }
  }

  private static CanonicalPlayableTarget lobbyTarget() {
    return new CanonicalPlayableTarget(
        "gameplay",
        "studio",
        UUID.randomUUID(),
        "forest",
        "Forest",
        UUID.randomUUID(),
        "public",
        "Live",
        101,
        202,
        UUID.randomUUID(),
        "SHARED",
        UUID.randomUUID(),
        UUID.randomUUID(),
        303,
        1,
        7,
        "d".repeat(64),
        82,
        "original-open",
        "a".repeat(64),
        OriginKind.NO_PRIOR_POINTER,
        null,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "sha256:" + "c".repeat(64),
        27,
        "sha256:" + "f".repeat(64),
        Outcome.COMMITTED,
        false,
        CLOCK.instant().minusSeconds(1),
        "ALLOW_NEW");
  }

  private InitialGameplayLoginCleanupOwner cleanup(
      InitialGameplayLoginContextRedisClient client, CanonicalGameplayLoginAccountClient account) {
    schema = "gs_context_" + UUID.randomUUID().toString().replace("-", "");
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    dataSource.setSchema(schema);
    journalDataSource = dataSource;
    CanonicalGameplayIssuerTestFixtures.migrateSchema(
        dataSource,
        schema,
        "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize(),
        null);
    journal =
        new InitialGameplayLoginCoordinationJournalRepository(
            DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES));
    return new InitialGameplayLoginCleanupOwner(
        journal,
        new InitialGameplayLoginRedisAttemptClosure(client),
        account,
        new DataSourceTransactionManager(dataSource));
  }

  private static InitialGameplayLoginContextRedisClient client(
      TracedProvider provider, ControlledAuthority authority, int replicas) {
    return client(
        provider, authority, new AcknowledgementPolicy(Profile.REPLICATED, 1, replicas, 500));
  }

  private static InitialGameplayLoginContextRedisClient client(
      TracedProvider provider, ControlledAuthority authority, AcknowledgementPolicy policy) {
    return new InitialGameplayLoginContextRedisClient(
        new InitialGameplayLoginRedisBinding(BINDING, provider, policy),
        RedisScriptCatalog.loadInstalled(
            InitialGameplayLoginContextRedisIntegrationTest.class.getClassLoader()),
        authority);
  }

  private static RedisClient redis(String identity, String password) {
    var builder = RedisURI.Builder.redis("127.0.0.1", PRIMARY.getMappedPort(PORT));
    if (identity != null) builder.withAuthentication(identity, password);
    var uri = builder.build();
    uri.setTimeout(Duration.ofSeconds(5));
    var client = PinnedRedisClient.create(uri);
    client.setOptions(
        ClientOptions.builder()
            .autoReconnect(false)
            .protocolVersion(ProtocolVersion.RESP2)
            .build());
    return client;
  }

  private static InitialGameplayLoginAttemptCoordinates coordinates() {
    return new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 7);
  }

  private static InitialGameplayLoginAttemptCoordinates coordinates(AuthenticateRequest request) {
    return new InitialGameplayLoginAttemptCoordinates(
        UUID.fromString(request.getRequestId()),
        UUID.fromString(request.getSourceContext().getCallerContextId()),
        1L);
  }

  private static InitialGameplayLoginAttemptCoordinates coordinates(
      net.firedevops.firemud.account.v1.RetireInitialGameplayLoginRequest request) {
    return new InitialGameplayLoginAttemptCoordinates(
        UUID.fromString(request.getRequestId()), UUID.fromString(request.getCallerContextId()), 1L);
  }

  private static InitialGameplayLoginTokenWitness witness(CanonicalGameplayLoginResult result) {
    var evidence = result.evidence();
    return InitialGameplayLoginTokenWitness.newBuilder()
        .setTokenJti(evidence.tokenJti().toString())
        .setTokenSha256(evidence.tokenSha256())
        .setTokenGeneration(Long.parseLong(evidence.tokenGeneration()))
        .setIssuanceFence(Long.parseLong(evidence.issuanceFence()))
        .build();
  }

  private void own(InitialGameplayLoginAttemptCoordinates original) {
    String key = InitialGameplayLoginContextRedisKeys.contextKey(original.callerContextId());
    assertThat(admin.get(ascii(key))).isNull();
    ownedKeys.add(key);
  }

  private void seed(InitialGameplayLoginAttemptCoordinates original) {
    own(original);
    admin.set(key(original), InitialGameplayLoginContextState.pending(original).encode());
  }

  private static byte[] key(InitialGameplayLoginAttemptCoordinates original) {
    return ascii(InitialGameplayLoginContextRedisKeys.contextKey(original.callerContextId()));
  }

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }

  private enum Keyword implements ProtocolKeyword {
    ACL,
    WAITAOF;

    @Override
    public byte[] getBytes() {
      return name().getBytes(StandardCharsets.US_ASCII);
    }
  }

  private static boolean containsSequence(byte[] value, byte[] sequence) {
    for (int i = 0; i + sequence.length <= value.length; i++) {
      if (Arrays.equals(Arrays.copyOfRange(value, i, i + sequence.length), sequence)) return true;
    }
    return false;
  }

  /** Test-only RESP2 relay drops the first sufficient WAITAOF response, never its request. */
  private static final class AckResponseDropper implements AutoCloseable {
    private final ServerSocket listener;
    private final int upstreamPort;
    private final AcknowledgementPolicy policy;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicBoolean dropNext = new AtomicBoolean(true);
    private final CountDownLatch dropped = new CountDownLatch(1);
    private final AtomicReference<AofCounts> acknowledgedBeforeDrop = new AtomicReference<>();
    private final AtomicReference<String> lastWaitAofResponse =
        new AtomicReference<>("not observed");

    private AckResponseDropper(int upstreamPort, AcknowledgementPolicy policy) throws IOException {
      this.upstreamPort = upstreamPort;
      this.policy = policy;
      listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
      workers.submit(() -> {
        while (!stopping.get()) {
          try {
            var downstream = listener.accept();
            sockets.add(downstream);
            workers.submit(() -> relay(downstream));
          } catch (IOException disconnected) {
            if (!stopping.get())
              throw new IllegalStateException("Controlled loopback relay unavailable");
          }
        }
      });
    }

    private int port() {
      return listener.getLocalPort();
    }

    private void relay(Socket downstream) {
      try (downstream;
          var upstream = new Socket("127.0.0.1", upstreamPort)) {
        sockets.add(upstream);
        downstream.setSoTimeout(5_000);
        upstream.setSoTimeout(5_000);
        while (!stopping.get()) {
          byte[] request = frame(downstream.getInputStream());
          upstream.getOutputStream().write(request);
          upstream.getOutputStream().flush();
          byte[] response = frame(upstream.getInputStream());
          boolean waitAof =
              new String(request, StandardCharsets.US_ASCII).startsWith("*4\r\n$7\r\nWAITAOF\r\n");
          if (waitAof) {
            var counts = aofCounts(response);
            lastWaitAofResponse.set(counts.map(AofCounts::toString).orElse("non-count response"));
            if (counts.filter(value -> value.satisfies(policy)).isPresent()
                && dropNext.compareAndSet(true, false)) {
              // Only a genuine sufficient ACK qualifies the network response-loss boundary.
              acknowledgedBeforeDrop.set(counts.orElseThrow());
              dropped.countDown();
              return;
            }
          }
          downstream.getOutputStream().write(response);
          downstream.getOutputStream().flush();
        }
      } catch (IOException disconnected) {
        // Connection interruption is the controlled boundary; never print AUTH or token frames.
      } finally {
        sockets.remove(downstream);
      }
    }

    private static Optional<AofCounts> aofCounts(byte[] response) {
      String[] fields = new String(response, StandardCharsets.US_ASCII).split("\r\n", -1);
      if (fields.length != 4
          || !fields[0].equals("*2")
          || !fields[3].isEmpty()
          || !fields[1].matches(":(0|[1-9][0-9]*)")
          || !fields[2].matches(":(0|[1-9][0-9]*)")) return Optional.empty();
      try {
        return Optional.of(
            new AofCounts(
                Long.parseLong(fields[1].substring(1)), Long.parseLong(fields[2].substring(1))));
      } catch (NumberFormatException malformed) {
        return Optional.empty();
      }
    }

    private record AofCounts(long local, long replicas) {
      private boolean satisfies(AcknowledgementPolicy policy) {
        return local >= policy.requiredLocalAofCount()
            && replicas >= policy.requiredReplicaAofCount();
      }
    }

    private static byte[] frame(InputStream input) throws IOException {
      var bytes = new ByteArrayOutputStream();
      readFrame(input, bytes);
      return bytes.toByteArray();
    }

    private static void readFrame(InputStream input, ByteArrayOutputStream bytes)
        throws IOException {
      int kind = input.read();
      if (kind < 0) throw new EOFException();
      bytes.write(kind);
      String line = line(input, bytes);
      if (kind == '$') {
        int length = Integer.parseInt(line);
        if (length < -1 || length > 64 * 1024) throw new IOException("Bounded RESP bulk rejected");
        if (length >= 0) {
          byte[] body = input.readNBytes(length + 2);
          if (body.length != length + 2) throw new EOFException();
          bytes.write(body);
        }
      } else if (kind == '*') {
        int length = Integer.parseInt(line);
        if (length < -1 || length > 128) throw new IOException("Bounded RESP array rejected");
        for (int i = 0; i < length; i++) readFrame(input, bytes);
      } else if (kind != '+' && kind != '-' && kind != ':') {
        throw new IOException("Unsupported RESP2 frame");
      }
    }

    private static String line(InputStream input, ByteArrayOutputStream bytes) throws IOException {
      var line = new ByteArrayOutputStream();
      while (line.size() < 1024) {
        int value = input.read();
        if (value < 0) throw new EOFException();
        bytes.write(value);
        if (value == '\r') {
          int newline = input.read();
          if (newline != '\n') throw new IOException("Invalid RESP delimiter");
          bytes.write(newline);
          return line.toString(StandardCharsets.US_ASCII);
        }
        line.write(value);
      }
      throw new IOException("Bounded RESP line rejected");
    }

    @Override
    public void close() throws IOException {
      stopping.set(true);
      listener.close();
      for (Socket socket : sockets) socket.close();
      workers.shutdownNow();
      try {
        if (!workers.awaitTermination(5, TimeUnit.SECONDS))
          throw new IOException("Controlled relay did not stop");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IOException("Controlled relay shutdown interrupted");
      }
    }
  }

  /** Stipulates external authority; never presented as a production qualification provider. */
  private static final class ControlledAuthority
      implements InitialGameplayLoginCoordinationQualification {
    private String condition = "valid";
    private boolean current = true;
    private boolean active;

    @Override
    public Optional<Lease> acquire(String scope, String binding) {
      assertThat(scope).isEqualTo(InitialGameplayLoginContextRedisKeys.FAMILY_SCOPE);
      assertThat(binding).isEqualTo(BINDING);
      if (condition.equals("unavailable")) return Optional.empty();
      active = true;
      return Optional.of(
          new Lease() {
            @Override
            public String scope() {
              return condition.equals("scope") ? "session:game:wrong:" : scope;
            }

            @Override
            public String protectedBindingId() {
              return condition.equals("binding") ? "other-binding" : binding;
            }

            @Override
            public long fence() {
              return condition.equals("fence") ? 0 : 37;
            }

            @Override
            public void requireCurrent() {
              if (!active || !current || condition.equals("withdrawn"))
                throw new IllegalStateException("Controlled external qualification unavailable");
            }

            @Override
            public void close() {
              active = false;
            }
          });
    }
  }

  /** Private scoped observation/fault gates; every successful command delegates to real Redis. */
  private static final class TracedProvider
      implements Supplier<StatefulRedisConnection<byte[], byte[]>> {
    private final RedisClient client;
    private final List<List<String>> traces = new ArrayList<>();
    private String fault = "none";
    private Runnable beforeEval = () -> {};
    private Runnable afterAck = () -> {};
    private final AtomicInteger opened = new AtomicInteger();
    private byte[] expectedReadback;

    private TracedProvider(RedisClient client) {
      this.client = client;
    }

    @Override
    @SuppressWarnings("unchecked")
    public StatefulRedisConnection<byte[], byte[]> get() {
      var connection = client.connect(ByteArrayCodec.INSTANCE);
      assertThat(connection.getOptions().isAutoReconnect()).isFalse();
      int index = opened.getAndIncrement();
      var trace = new ArrayList<String>();
      traces.add(trace);
      return (StatefulRedisConnection<byte[], byte[]>)
          Proxy.newProxyInstance(
              StatefulRedisConnection.class.getClassLoader(),
              new Class<?>[] {StatefulRedisConnection.class},
              (proxy, method, args) -> {
                if (method.getName().equals("close")) trace.add("close");
                if (!method.getName().equals("sync")) return invoke(connection, method, args);
                var commands = connection.sync();
                return Proxy.newProxyInstance(
                    RedisCommands.class.getClassLoader(),
                    new Class<?>[] {RedisCommands.class},
                    (commandProxy, command, arguments) -> {
                      String name = command.getName();
                      trace.add(name);
                      boolean waitAof =
                          name.equals("dispatch")
                              && arguments != null
                              && arguments[0] instanceof ProtocolKeyword keyword
                              && new String(keyword.getBytes(), StandardCharsets.US_ASCII)
                                  .equals("WAITAOF");
                      if (waitAof) trace.add("WAITAOF");
                      try {
                        if (name.equals("evalsha")) beforeEval.run();
                        if (name.equals("get") && index == 1 && fault.equals("readback")) {
                          connection.close();
                          throw new IllegalStateException(
                              "Controlled independent readback connection interrupted");
                        }
                        Object answer = invoke(commands, command, arguments);
                        if (name.equals("evalsha")) recordLongReply(trace, "evalsha", answer);
                        if (name.equals("get")) recordGet(trace, index, answer);
                        if (name.equals("pttl")) recordLongReply(trace, "pttl", answer);
                        if (waitAof) {
                          recordWaitAofReply(trace, answer);
                          afterAck.run();
                          if (fault.equals("lost-ack")) {
                            connection.close();
                            throw new IllegalStateException(
                                "Controlled physical acknowledgement response delivery lost");
                          }
                        }
                        return answer;
                      } catch (Throwable failure) {
                        trace.add(
                            "commandException="
                                + (waitAof ? "WAITAOF" : name)
                                + ":"
                                + failure.getClass().getName());
                        throw failure;
                      }
                    });
              });
    }

    private void recordGet(List<String> trace, int connectionIndex, Object answer) {
      boolean present = answer instanceof byte[];
      trace.add("getPresent=" + present);
      if (connectionIndex == 1 && expectedReadback != null) {
        trace.add(
            "readbackMatchesExpected="
                + (answer instanceof byte[] bytes && Arrays.equals(expectedReadback, bytes)));
      }
    }

    private static void recordLongReply(List<String> trace, String command, Object answer) {
      if (answer instanceof Long value) trace.add(command + "Result=" + value);
      else trace.add(command + "ReplyType=" + replyType(answer));
    }

    private static void recordWaitAofReply(List<String> trace, Object answer) {
      if (answer instanceof List<?> counts
          && counts.size() == 2
          && counts.get(0) instanceof Long local
          && counts.get(1) instanceof Long replicas) {
        trace.add("WAITAOFCounts=local:" + local + ",replicas:" + replicas);
      } else {
        trace.add("WAITAOFReplyType=" + replyType(answer));
      }
    }

    private static String replyType(Object answer) {
      return answer == null ? "null" : answer.getClass().getName();
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
      try {
        return method.invoke(target, args);
      } catch (InvocationTargetException failure) {
        throw failure.getCause();
      }
    }
  }

  private static CanonicalGameplayLoginResult validatedResult(
      InitialGameplayLoginAttemptCoordinates original, UUID jti) throws Exception {
    var request =
        AuthenticateRequest.newBuilder()
            .setRequestId(original.requestId().toString())
            .setEmail("player@example.test")
            .setPassword("fixture-transient-secret")
            .setSourceContext(
                GameplayLoginSourceContext.newBuilder()
                    .setCallerContextId(original.callerContextId().toString())
                    .setCanonicalClientAddress("203.0.113.10")
                    .setTransportClass(
                        GameplayLoginTransportClass
                            .GAMEPLAY_LOGIN_TRANSPORT_CLASS_TRUSTED_TCP_PROXY))
            .build();
    return validatedResult(request, jti);
  }

  private static CanonicalGameplayLoginResult validatedResult(AuthenticateRequest request, UUID jti)
      throws Exception {
    var original = coordinates(request);
    var claims =
        new LinkedHashMap<String, Object>(
            Map.ofEntries(
                Map.entry("iss", GameSessionAccountDelegationProfile.ISSUER),
                Map.entry("aud", GameSessionAccountDelegationProfile.AUDIENCE),
                Map.entry("sub", ACCOUNT.toString()),
                Map.entry("accountId", ACCOUNT.toString()),
                Map.entry("jti", jti.toString()),
                Map.entry("iat", NOW),
                Map.entry("nbf", NOW),
                Map.entry("exp", NOW + 120),
                Map.entry("tokenGeneration", "1"),
                Map.entry("issuanceFence", "1"),
                Map.entry("membershipVersion", Map.of()),
                Map.entry(
                    "authorityTuple", GameSessionAccountDelegationProfile.authorityTuple(1, 1))));
    var encoder = Base64.getUrlEncoder().withoutPadding();
    String input =
        encoder.encodeToString(
                "{\"alg\":\"RS256\",\"kid\":\"test-key\",\"typ\":\"JWT\"}"
                    .getBytes(StandardCharsets.UTF_8))
            + "."
            + encoder.encodeToString(JSON.writeValueAsBytes(claims));
    var signature = Signature.getInstance("SHA256withRSA");
    signature.initSign(keys.getPrivate());
    signature.update(input.getBytes(StandardCharsets.US_ASCII));
    String token = input + "." + encoder.encodeToString(signature.sign());
    var response =
        AuthenticateResponse.newBuilder()
            .setAuthToken(token)
            .setAccountId(ACCOUNT.toString())
            .setRequestId(original.requestId().toString())
            .setCallerContextId(original.callerContextId().toString())
            .setTokenJti(jti.toString())
            .setTokenSha256(
                HexFormat.of()
                    .formatHex(
                        MessageDigest.getInstance("SHA-256")
                            .digest(token.getBytes(StandardCharsets.US_ASCII))))
            .setTokenProfile(GameSessionAccountDelegationProfile.PROFILE)
            .setIssuedAtEpochSeconds(NOW)
            .setNotBeforeEpochSeconds(NOW)
            .setExpiresAtEpochSeconds(NOW + 120)
            .setTokenGeneration("1")
            .setIssuanceFence("1")
            .setAuthorityTupleCanonicalJson(canonical(claims.get("authorityTuple")))
            .setOutboxCheckpointsCanonicalJson(
                canonical(
                    List.of(
                        Map.of(
                            "outboxStreamKey",
                            "account:auth-authority:v1:account/" + ACCOUNT,
                            "outboxSequence",
                            "0"),
                        Map.of(
                            "outboxStreamKey",
                            "account:auth-authority:v1:issuer/"
                                + GameSessionAccountDelegationProfile.ISSUER,
                            "outboxSequence",
                            "0"))))
            .setOutboxSourceEventEvidenceCanonicalJson(canonical(List.of()))
            .build();
    return CanonicalGameplayLoginResult.fromAuthenticatedResponse(
        response, request, verifier(), CLOCK);
  }

  private static ByteString canonical(Object value) throws Exception {
    return ByteString.copyFrom(
        Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value)));
  }

  private static AccountAsymmetricJwtVerifier verifier() throws Exception {
    var pin =
        new AccountPublicJwksCache.SourceIdentity(
            "test",
            "cluster-a",
            "11111111-1111-4111-8111-111111111111",
            "test",
            "22222222-2222-4222-8222-222222222222",
            "33333333-3333-4333-8333-333333333333",
            "binding-7",
            "https://kubernetes.example:6443",
            "a".repeat(64));
    var key = (RSAPublicKey) keys.getPublic();
    String jwks =
        JSON.writeValueAsString(
            Map.of(
                "keys",
                List.of(
                    Map.of(
                        "kty",
                        "RSA",
                        "use",
                        "sig",
                        "alg",
                        "RS256",
                        "kid",
                        "test-key",
                        "n",
                        unsigned(key.getModulus().toByteArray()),
                        "e",
                        unsigned(key.getPublicExponent().toByteArray())))));
    var cache =
        new AccountPublicJwksCache(
            () ->
                new AccountPublicJwksCache.PublicJwksSnapshot(
                    pin, jwks.getBytes(StandardCharsets.UTF_8)),
            pin,
            CLOCK,
            Duration.ofSeconds(30));
    return new AccountAsymmetricJwtVerifier(cache, CLOCK);
  }

  private static String unsigned(byte[] bytes) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(
            bytes.length > 1 && bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
  }
}
