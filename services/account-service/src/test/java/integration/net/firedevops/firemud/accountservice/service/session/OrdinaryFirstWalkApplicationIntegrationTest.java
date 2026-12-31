package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.Message;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.firedevops.firemud.account.v1.AccountBrowserSignInServiceGrpc;
import net.firedevops.firemud.account.v1.AccountJwtSignerMaterializationServiceGrpc;
import net.firedevops.firemud.account.v1.EnrollBootstrapRequest;
import net.firedevops.firemud.account.v1.GetCurrentGenerationRequestRequest;
import net.firedevops.firemud.account.v1.GetCurrentPromotionRequestRequest;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapRequest;
import net.firedevops.firemud.account.v1.RecordGenerationResultRequest;
import net.firedevops.firemud.account.v1.RecordPrivatePromotionResultRequest;
import net.firedevops.firemud.account.v1.RecordSecretObservationRequest;
import net.firedevops.firemud.accountjwtmaterializer.CanonicalMaterializerDriver;
import net.firedevops.firemud.accountservice.AccountServiceApplication;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding.ParsedBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.dto.CreateAccountRequest;
import net.firedevops.firemud.accountservice.repository.AccountJwtJwksPublicationRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.TrustFence;
import net.firedevops.firemud.accountservice.service.AccountService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseCacheFixture;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.CredentialSourceContext;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Outcome;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.impl.AccountBrowserSignInGrpcService;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationAdmissionCoordinationQualification.Lease;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.springcloudgateway.config.GatewayHeaderTrustProperties;
import net.firedevops.firemud.springcloudgateway.config.GatewayTcpProxyListenerProperties;
import net.firedevops.firemud.springcloudgateway.filter.BrowserSignInFilter;
import net.firedevops.firemud.springcloudgateway.filter.HeaderTrustFilter;
import net.firedevops.firemud.springcloudgateway.filter.TcpProxyTrustPolicy;
import net.firedevops.firemud.test.FiremudAuthTestProperties;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.awaitility.Awaitility;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The real Account application in first-walk mode with its own owners, PostgreSQL and Redis, and
 * the real materializer calling it over mutual TLS. Only Kubernetes is a double: its API, the
 * protected files it mounts, and the validator Pods it would list.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class OrdinaryFirstWalkApplicationIntegrationTest {
  private static final int[] PORTS = {
    FirstWalkPorts.ACCOUNT_DRAFT_ORDER,
    FirstWalkPorts.ACCOUNT_PUBLICATION,
    FirstWalkPorts.ACCOUNT_LAUNCH_PROTECTION,
    FirstWalkPorts.ACCOUNT_TENANT_AUTHORIZATION,
    FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY,
    FirstWalkPorts.ACCOUNT_OPERATOR
  };
  private static final String GATEWAY = "spring-cloud-gateway";
  private static final String OTHER_WORKLOAD = "game-session-service";
  private static final String MATERIALIZER = "jwt-signer-materializer";
  private static final String NAMESPACE = "playable-dev";
  private static final String API_DIGEST = "c".repeat(64);
  private static final String API_REVISION = "api-r1";
  private static final String PASSWORD = "test-only-password";
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> coordination =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .withNetworkAliases("first-walk-coordination")
          .withExposedPorts(6379)
          .withCommand(
              "redis-server", "--appendonly", "yes", "--protected-mode", "no", "--bind", "0.0.0.0");

  @Container
  static GenericContainer<?> replica =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .dependsOn(coordination)
          .withCommand(
              "redis-server",
              "--appendonly",
              "yes",
              "--protected-mode",
              "no",
              "--replicaof",
              "first-walk-coordination",
              "6379");

  @Container
  static GenericContainer<?> cache =
      new GenericContainer<>(AccountCredentialAbuseCacheFixture.QUALIFIED_REDIS_IMAGE)
          .withExposedPorts(6379)
          .withCommand(
              "redis-server",
              "--protected-mode",
              "no",
              "--save",
              "",
              "--maxmemory",
              "64mb",
              "--maxmemory-policy",
              "allkeys-lru");

  private static final String SCHEMA = "account_service";

  @TempDir Path directory;
  private final Map<String, Supplier<Object>> properties = new TreeMap<>();
  private FirstWalkTestInstall install;
  private Path privateMount;
  private Path publicMount;
  private AccountJwtSignerMaterializerTrustBinding.Binding trust;
  private ControlledJwksTransport kubernetes;
  private AccountJwtPreparedPublicationPostgresFixture validators;
  private int grpcPort;
  private ConfigurableApplicationContext running;

  @BeforeEach
  void install() throws Exception {
    install = AccountFirstWalkTestInstall.create(directory, MATERIALIZER, GATEWAY, OTHER_WORKLOAD);
    PostgresBackedServiceTestSupport.registerPostgresService(properties::put, postgres, SCHEMA);
    PostgresBackedServiceTestSupport.registerRedisService(properties::put, coordination);
    install.register(properties::put);
    try (var socket = new ServerSocket(0)) {
      grpcPort = socket.getLocalPort();
    }
    privateMount = Files.createDirectory(directory.resolve("jwt"));
    publicMount = Files.createDirectory(directory.resolve("jwks"));
    var peer = "spiffe://firemud/ns/" + NAMESPACE + "/sa/" + MATERIALIZER;
    var pins =
        List.of(spki(install.caller(directory.resolve("caller"), MATERIALIZER).getCertChain()));
    trust =
        new AccountJwtSignerMaterializerTrustBinding.Binding(
            "prod",
            "prod-cluster-1",
            NAMESPACE,
            FirstWalkTestInstall.CLUSTER_UID,
            FirstWalkTestInstall.NAMESPACE_UID,
            peer,
            pins,
            "trust-r1",
            AccountJwtSignerMaterializerTrustBinding.computeBindingDigest(
                "trust-r1",
                "prod",
                "prod-cluster-1",
                NAMESPACE,
                FirstWalkTestInstall.CLUSTER_UID,
                FirstWalkTestInstall.NAMESPACE_UID,
                peer,
                pins));
    kubernetes =
        new ControlledJwksTransport(
            new ParsedBinding(
                API_REVISION,
                "prod",
                "prod-cluster-1",
                URI.create("https://kubernetes.test:6443"),
                "kubernetes.test",
                Path.of("unused-ca.pem"),
                "b".repeat(64),
                Path.of("unused-token"),
                NAMESPACE,
                FirstWalkTestInstall.CLUSTER_UID,
                FirstWalkTestInstall.NAMESPACE_UID,
                "system:serviceaccount:" + NAMESPACE + ":account-service",
                API_DIGEST));
    kubernetes.projectPublishedData =
        () -> {
          try {
            for (var file : List.of("jwks.json", "jwt-generation.json")) {
              Files.writeString(publicMount.resolve(file), kubernetes.data.get(file));
            }
          } catch (IOException failure) {
            throw new IllegalStateException(failure);
          }
        };
  }

  /** Tests start on fresh or reused Redis, so neither depends on running second. */
  @BeforeEach
  void redisUsers() {
    users();
  }

  @AfterEach
  void stop() throws Exception {
    if (running != null) running.close();
    try (var connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }
  }

  @Test
  void aFreshInstallWaitsForItsPromotedSignerAndARestartAcceptsOnlyThatKey() throws Exception {
    start();
    Thread.sleep(1500);
    assertThat(health()).isEqualTo(Status.DOWN);
    assertThat(listening()).isEmpty();

    promoteFirstSigner();
    awaitServing();
    assertThat(running.getBeansOfType(AccountConnectTokenIssuanceOwner.class)).isEmpty();

    // A restart needs no materializer: the same mounted key is enough.
    restart();
    awaitServing();
    stopRunning();
    assertThat(listening()).isEmpty();

    var key = Files.readString(privateMount.resolve("current.key"));
    Files.delete(privateMount.resolve("current.key"));
    refuses("the mounted signing key is not Account's ACTIVE signer");
    Files.writeString(privateMount.resolve("current.key"), anotherKeyUnderTheSameKid(key));
    refuses("the mounted signing key is not Account's ACTIVE signer");
    Files.writeString(privateMount.resolve("current.key"), key);

    install.write("account-abuse-hmac/key", "9f".repeat(32));
    refuses("account-abuse-hmac is not the key this installation started with");
    install.write("account-abuse-hmac/key", "1a".repeat(32));
    install.write("creator-terms/document", "Other terms.");
    assertThatThrownBy(this::start).isNotNull();
    install.write("creator-terms/document", "Test-only terms.");

    start();
    awaitServing();
  }

  @Test
  void signInLimitsAndTenantCreationUseTheRealRedisFacts() throws Exception {
    start();
    assertThat(running.getBeansOfType(AccountBrowserSignInGrpcService.class)).isEmpty();
    var limits = running.getBean(AccountCredentialAbuseService.class);
    var source = new CredentialSourceContext("192.0.2.7", Transport.HTTP);
    allowTimeInWindow();
    for (int i = 0; i < 5; i++) {
      var admitted = limits.admit(source, "first@example.test");
      assertThat(admitted.outcome()).isEqualTo(Outcome.ADMITTED);
      assertThat(limits.recordFailure(admitted.permit()).outcome())
          .isEqualTo(Outcome.FAILURE_RECORDED);
    }
    assertThat(limits.admit(source, "first@example.test").outcome()).isEqualTo(Outcome.RETRY_LATER);
    assertThat(limits.admit(source, "second@example.test").outcome()).isEqualTo(Outcome.ADMITTED);
    // Players spend their own counts, never the operator's.
    var players = running.getBean(AccountPlayerSignInLimits.class);
    for (int i = 0; i < 6; i++) {
      String expected = i < 5 ? "AUTH_INVALID_CREDENTIALS" : "AUTH_RETRY_LATER";
      assertThatThrownBy(() ->
              players.signIn(
                  "192.0.2.7",
                  Transport.TCP_PROXY,
                  "second@example.test",
                  () -> {
                    throw new AuthenticationException("AUTH_INVALID_CREDENTIALS", "Denied");
                  }))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              refusal -> assertThat(refusal.getCode()).isEqualTo(expected));
    }
    assertThat(
            players.<String>signIn(
                "192.0.2.8", Transport.TCP_PROXY, "second@example.test", () -> "signed in"))
        .isEqualTo("signed in");
    assertThat(limits.admit(source, "second@example.test").outcome()).isEqualTo(Outcome.ADMITTED);
    webSignInsShareOneCountPerName(players);

    var qualification =
        running.getBean(AccountTenantCreationAdmissionCoordinationQualification.class);
    var scope = AccountTenantCreationAdmissionRedisKeys.QUALIFICATION_SCOPE;
    var binding = AccountFirstWalkTestInstall.BINDING_ID;
    // The installer observed a new primary but lost its SQL session before publishing the
    // new file. The old file still names the old process, even after the lock disappears.
    try (var installer = installerConnection()) {
      assertThat(lock(installer)).isTrue();
      assertThat(qualification.acquire(scope, binding)).isEmpty();
    }
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .until(OrdinaryFirstWalkApplicationIntegrationTest::installerCanReset);
    assertThatThrownBy(() -> qualification.acquire(scope, binding))
        .hasMessageContaining("Coordination primary is unavailable");
    install.write("coordination-binding/binding.json", "{}");
    assertThatThrownBy(() -> qualification.acquire(scope, binding)).isNotNull();
    assertThat(installerCanReset()).isTrue();
    AccountFirstWalkTestInstall.binding(install, 7, runId());
    assertThat(qualification.acquire(scope, "another-binding")).isEmpty();
    try (var held = qualification.acquire(scope, binding).orElseThrow()) {
      assertThat(held.fence()).isEqualTo(7);
      assertThat(installerCanReset()).isFalse();
      held.requireCurrent();
      AccountFirstWalkTestInstall.binding(install, 8, runId());
      assertThatThrownBy(held::requireCurrent).hasMessageContaining("unavailable");
    }
    try (var installer = installerConnection()) {
      assertThat(lock(installer)).isTrue();
      assertThat(qualification.acquire(scope, binding)).isEmpty();
      unlock(installer);
    }
    aLostLeaseStillKeepsTheInstallerOutUntilTheTransactionEnds(scope, binding);
    // Leases never take the whole pool, and every one of them comes back.
    for (int round = 0; round < 2; round++) {
      var leases = new ArrayList<Lease>();
      for (int i = 0; i < AccountFirstWalkCoordinationQualification.LEASES; i++) {
        leases.add(qualification.acquire(scope, binding).orElseThrow());
      }
      assertThat(qualification.acquire(scope, binding)).isEmpty();
      leases.forEach(Lease::close);
    }
    assertThat(installerCanReset()).isTrue();
  }

  /** The lease's own connection dies after the last check, before the transaction commits. */
  private void aLostLeaseStillKeepsTheInstallerOutUntilTheTransactionEnds(
      String scope, String binding) throws Exception {
    AccountFirstWalkTestInstall.binding(install, 8, runId());
    var transaction = new TransactionTemplate(running.getBean(PlatformTransactionManager.class));
    try (var installer = installerConnection();
        var held =
            running
                .getBean(AccountTenantCreationAdmissionCoordinationQualification.class)
                .acquire(scope, binding)
                .orElseThrow()) {
      int lease = leaseBackend(installer);
      transaction.executeWithoutResult(ignored -> {
        held.requireCurrent();
        terminate(installer, lease);
        // Before any second check, which would itself join the lock.
        assertThat(installerCanResetNow()).isFalse();
        assertThatThrownBy(held::requireCurrent).hasMessageContaining("unavailable");
      });
      assertThat(installerCanReset()).isTrue();
    }
  }

  private static int leaseBackend(java.sql.Connection installer) throws Exception {
    try (var statement = installer.createStatement();
        var result =
            statement.executeQuery(
                "SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND mode = 'ShareLock'")) {
      assertThat(result.next()).isTrue();
      int pid = result.getInt(1);
      assertThat(result.next()).isFalse();
      return pid;
    }
  }

  private static void terminate(java.sql.Connection installer, int pid) {
    try (var statement = installer.prepareStatement("SELECT pg_terminate_backend(?, 5000)")) {
      statement.setInt(1, pid);
      try (var result = statement.executeQuery()) {
        assertThat(result.next() && result.getBoolean(1)).isTrue();
      }
    } catch (java.sql.SQLException failed) {
      throw new IllegalStateException(failed);
    }
  }

  private static boolean installerCanResetNow() {
    try {
      return installerCanReset();
    } catch (Exception failed) {
      throw new IllegalStateException(failed);
    }
  }

  private static void allowTimeInWindow() throws InterruptedException {
    // The limits count per window, so the whole sequence must fit in one.
    long window = AccountFirstWalkCredentialAbuse.POLICY.window().toMillis();
    long left = window - System.currentTimeMillis() % window;
    if (left < 30_000) Thread.sleep(left);
  }

  @Test
  void browserPasswordsAreCountedByAuthenticatedGatewayOrigin() throws Exception {
    properties.put("firemud.first-walk.browser.enabled", () -> "true");
    start();
    assertThat(running.getBeansOfType(AccountConnectTokenIssuanceOwner.class)).hasSize(1);
    assertThat(running.getBeansOfType(AccountConnectTokenLoginVerifier.class)).hasSize(1);
    String name = "browser@example.test";
    var player =
        running
            .getBean(AccountService.class)
            .createAccount(new CreateAccountRequest("browser", name, PASSWORD));
    assertThat(webSignIn(true, name)).isEqualTo(403);
    assertThat(webSignIn(false, name)).isEqualTo(403);
    var request =
        IssuePlayerBootstrapRequest.newBuilder().addAccountIdentifier(name).addSecret(PASSWORD);
    var other = callerChannel(OTHER_WORKLOAD);
    try {
      refused(
          other,
          request.clone().addCanonicalClientAddress("192.0.2.10").build(),
          io.grpc.Status.Code.PERMISSION_DENIED);
    } finally {
      other.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    var gateway = callerChannel(GATEWAY);
    try {
      for (var bad :
          List.of(
              request.build(),
              request.clone().addCanonicalClientAddress("invalid").build(),
              request.clone().addCanonicalClientAddress("0.0.0.0").build(),
              request
                  .clone()
                  .addCanonicalClientAddress("192.0.2.10")
                  .addCanonicalClientAddress("192.0.2.11")
                  .build())) {
        refused(gateway, bad, io.grpc.Status.Code.INVALID_ARGUMENT);
      }
      var filter = new BrowserSignInFilter(gateway, (exchange, chain) -> chain.filter(exchange));
      allowTimeInWindow();
      // Each attempt forges different headers. The socket peer still spends its own five.
      for (int i = 1; i <= 5; i++) {
        browserPost(
            filter,
            "192.0.2.10",
            "203.0.113." + i,
            name,
            "wrong-password",
            401,
            "AUTH_INVALID_CREDENTIALS");
      }
      browserPost(filter, "192.0.2.10", "203.0.113.6", name, PASSWORD, 429, "AUTH_RETRY_LATER");
      browserPost(filter, "192.0.2.11", "192.0.2.10", name, PASSWORD, 200, player.id());

      // Distributed guessing of a fresh name must not block its owner's fresh address.
      String distributed = "distributed@example.test";
      var distributedPlayer =
          running
              .getBean(AccountService.class)
              .createAccount(new CreateAccountRequest("distributed", distributed, PASSWORD));
      for (int i = 1; i <= 5; i++) {
        browserPost(
            filter,
            "198.51.100." + i,
            "203.0.113.7",
            distributed,
            "wrong-password",
            401,
            "AUTH_INVALID_CREDENTIALS");
      }
      browserPost(
          filter,
          "198.51.100.6",
          "203.0.113.7",
          distributed,
          PASSWORD,
          200,
          distributedPlayer.id());

      // Private peers still share the same count per name.
      for (int i = 1; i <= 5; i++) {
        browserPost(
            filter,
            "10.1.0." + i,
            "203.0.113.7",
            name,
            "wrong-password",
            401,
            "AUTH_INVALID_CREDENTIALS");
      }
      browserPost(filter, "10.1.0.6", "203.0.113.8", name, PASSWORD, 429, "AUTH_RETRY_LATER");
    } finally {
      gateway.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private ManagedChannel callerChannel(String caller) throws Exception {
    var tls = install.caller(directory.resolve(caller), caller);
    return new GrpcChannelFactory()
        .buildChannelWithoutRetries("localhost:" + grpcPort, 6565, tls, false);
  }

  private static void refused(
      ManagedChannel channel, IssuePlayerBootstrapRequest request, io.grpc.Status.Code code) {
    var account =
        AccountBrowserSignInServiceGrpc.newBlockingStub(channel)
            .withDeadlineAfter(10, TimeUnit.SECONDS);
    assertThatThrownBy(() -> account.issuePlayerBootstrap(request))
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure -> assertThat(failure.getStatus().getCode()).isEqualTo(code));
  }

  private static void browserPost(
      BrowserSignInFilter filter,
      String peer,
      String spoofed,
      String name,
      String secret,
      int status,
      String expected) {
    var trust = new GatewayHeaderTrustProperties();
    var headers =
        new HeaderTrustFilter(
            trust,
            new TcpProxyTrustPolicy(
                new GatewayTcpProxyListenerProperties(),
                trust,
                8080,
                Clock.systemUTC(),
                Set.of("test")));
    var mapper = JsonMapper.builder().build();
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/auth/player-bootstrap")
                .remoteAddress(new InetSocketAddress(peer, 5000))
                .header("X-Client-IP", spoofed)
                .header("X-Forwarded-For", spoofed)
                .header("X-Proxy-Client-IP", spoofed)
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    mapper.writeValueAsString(
                        Map.of("accountIdentifier", name, "secret", secret))));
    var route =
        Route.async()
            .id("account-auth-player-bootstrap")
            .uri("http://account-service:8080")
            .predicate(ignored -> true)
            .build();
    exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route);
    headers
        .filter(
            exchange,
            verified ->
                filter.filter(
                    verified,
                    ignored -> {
                      throw new AssertionError("Credentials reached HTTP forwarding");
                    }))
        .block(Duration.ofSeconds(10));
    var response = exchange.getResponse();
    assertThat(Objects.requireNonNull(response.getStatusCode()).value()).isEqualTo(status);
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    var retryAfter = response.getHeaders().getFirst("Retry-After");
    if (status == 429) {
      assertThat(retryAfter).isNotNull();
      assertThat(Long.parseLong(retryAfter)).isPositive();
    } else {
      assertThat(retryAfter).isNull();
    }
    var body = mapper.readTree(response.getBodyAsString().block(Duration.ofSeconds(2)));
    if (status == 200) {
      assertThat(body.path("status").stringValue()).isEqualTo("SUCCESS");
      var data = body.path("data");
      assertThat(data.path("accountId").stringValue()).isEqualTo(expected);
      assertThat(data.path("bootstrapToken").stringValue()).isNotBlank();
      assertThat(data.path("issuedAt").stringValue()).isNotBlank();
      assertThat(data.path("expiresAt").stringValue()).isNotBlank();
    } else {
      assertThat(body.path("status").stringValue()).isEqualTo("ERROR");
      assertThat(body.path("error").path("code").stringValue()).isEqualTo(expected);
      assertThat(body.path("data").isNull()).isTrue();
    }
  }

  /** With browser mode off, the two direct routes still share a count. */
  private void webSignInsShareOneCountPerName(AccountPlayerSignInLimits players) throws Exception {
    for (int i = 0; i < 5; i++) {
      assertThat(webSignIn(i % 2 == 0, "web@example.test")).isEqualTo(401);
    }
    assertThat(webSignIn(true, "WEB@example.test ")).isEqualTo(429);
    assertThat(webSignIn(false, "web@example.test")).isEqualTo(429);
    assertThat(webSignIn(true, "someone-else@example.test")).isEqualTo(401);
    assertThat(
            players.<String>signIn(
                "192.0.2.9", Transport.TCP_PROXY, "web@example.test", () -> "signed in"))
        .isEqualTo("signed in");
  }

  private int webSignIn(boolean bootstrap, String name) throws Exception {
    String body =
        bootstrap
            ? "{\"accountIdentifier\":\"%s\",\"secret\":\"wrong-password\"}"
            : "{\"username\":\"%s\",\"password\":\"wrong-password\"}";
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + running.getEnvironment().getProperty("local.server.port")
                        + (bootstrap ? "/auth/player-bootstrap" : "/auth/login")))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.formatted(name)))
            .build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
  }

  /** The materializer's and readiness owners' normal steps, with Kubernetes' mounts by hand. */
  private void promoteFirstSigner() throws Exception {
    var tls = install.caller(directory.resolve("caller"), MATERIALIZER);
    ManagedChannel channel =
        NettyChannelBuilder.forAddress("localhost", grpcPort)
            .sslContext(
                GrpcSslContexts.forClient()
                    .trustManager(Path.of(tls.getCaCert()).toFile())
                    .keyManager(
                        Path.of(tls.getCertChain()).toFile(), Path.of(tls.getPrivateKey()).toFile())
                    .build())
            .build();
    try {
      var account = AccountJwtSignerMaterializationServiceGrpc.newBlockingStub(channel);
      var materializer =
          new CanonicalMaterializerDriver(
              NAMESPACE,
              FirstWalkTestInstall.CLUSTER_UID,
              FirstWalkTestInstall.NAMESPACE_UID,
              trust.bindingDigest(),
              trust.configRevision(),
              "55555555-5555-4555-8555-555555555555",
              (method, request) -> call(account, method, request));
      assertThat(materializer.observe()).isEqualTo("SECRET_OBSERVATION_RECORDED");
      assertThatThrownBy(materializer::reconcile).isNotNull();
      Files.write(privateMount.resolve("pending.key"), materializer.pendingBundle());

      var transaction = new TransactionTemplate(running.getBean(PlatformTransactionManager.class));
      var fence =
          new TrustFence(
              trust.expectedClusterIncarnationUid(),
              trust.expectedNamespaceUid(),
              trust.bindingDigest(),
              trust.configRevision());
      var generated =
          transaction.execute(ignored ->
              running
                  .getBean(AccountJwtSignerDesiredStateRepository.class)
                  .readCurrentGenerationResult(trust.accountBinding(), fence));
      validators =
          new AccountJwtPreparedPublicationPostgresFixture(
              trust.accountBinding(), fence, generated, API_DIGEST, API_REVISION);
      var publication = running.getBean(AccountJwtJwksPrepublicationService.class);
      publication.prepublishCurrentGeneration();
      publication.observeCurrentMountedCorrespondence();
      validators.completeReadiness(
          running.getBean(AccountJwtReadinessProbeRepository.class),
          transaction,
          running.getBean(DSLContext.class),
          privateMount,
          publicMount);
      assertThat(listening()).isEmpty();

      // The new Secret slot reaches the Pod only later, and the promotion waits for it.
      assertThatThrownBy(materializer::reconcile).isNotNull();
      Files.write(privateMount.resolve("current.key"), materializer.currentBundle());
      assertThat(materializer.reconcile()).isEqualTo("PRIVATE_PROMOTION_RECEIPT_RECORDED");
    } finally {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static Message call(
      AccountJwtSignerMaterializationServiceGrpc.AccountJwtSignerMaterializationServiceBlockingStub
          account,
      String method,
      Message request) {
    return switch (method) {
      case "enroll" -> account.enrollBootstrap((EnrollBootstrapRequest) request);
      case "generation" ->
          account.getCurrentGenerationRequest((GetCurrentGenerationRequestRequest) request);
      case "observe" -> account.recordSecretObservation((RecordSecretObservationRequest) request);
      case "record" -> account.recordGenerationResult((RecordGenerationResultRequest) request);
      case "promotion" ->
          account.getCurrentPromotionRequest((GetCurrentPromotionRequestRequest) request);
      case "promote" ->
          account.recordPrivatePromotionResult((RecordPrivatePromotionResultRequest) request);
      default -> throw new AssertionError(method);
    };
  }

  private void start() {
    var arguments = new ArrayList<String>();
    properties.forEach((name, value) -> arguments.add("--" + name + "=" + value.get()));
    arguments.add("--spring.config.import=classpath:account-main-application.yml");
    arguments.add("--spring.profiles.active=prod");
    arguments.add("--spring.main.allow-bean-definition-overriding=true");
    arguments.add("--spring.grpc.server.port=" + grpcPort);
    arguments.add("--" + FiremudAuthTestProperties.JWT_SECRET);
    arguments.add("--server.port=0");
    arguments.add("--firemud.mail.verification-url=https://account.test/verify-email?token=%s");
    running =
        new SpringApplicationBuilder(AccountServiceApplication.class)
            .initializers(context -> kubernetes((GenericApplicationContext) context))
            .run(arguments.toArray(String[]::new));
  }

  /** What Kubernetes supplies. Every other bean is the one production uses. */
  private void kubernetes(GenericApplicationContext context) {
    context
        .getBeanFactory()
        .registerSingleton("productionClassesOnly", new ProductionClassesOnly());
    var materializer = mock(AccountJwtSignerMaterializerTrustBinding.class);
    when(materializer.current()).thenReturn(Optional.of(trust));
    context.registerBean(
        "accountJwtSignerMaterializerTrustBinding",
        AccountJwtSignerMaterializerTrustBinding.class,
        () -> materializer);
    var api = mock(AccountJwtJwksApiBinding.class);
    when(api.current()).thenReturn(kubernetes.binding());
    context.registerBean("accountPublicJwksApiBinding", AccountJwtJwksApiBinding.class, () -> api);
    context.registerBean(
        "accountPublicJwksClient",
        AccountJwtJwksConfigMapClient.class,
        () -> new AccountJwtJwksConfigMapClient(() -> kubernetes));
    var inventory = mock(AccountJwtValidatorInventorySource.class);
    when(inventory.observe(any(AccountJwtValidatorInventorySource.ObservationContext.class)))
        .thenAnswer(call ->
            validators.currentInventory(context.getBean(DSLContext.class), call.getArgument(0)));
    when(inventory.observeReady(any()))
        .thenThrow(new AccountJwtValidatorInventorySource.InventoryUnavailableException());
    context.registerBean(
        "accountJwtValidatorInventory", AccountJwtValidatorInventorySource.class, () -> inventory);
    context.registerBean(
        "accountJwtPrepublication",
        AccountJwtJwksPrepublicationService.class,
        () ->
            new AccountJwtJwksPrepublicationService(
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                context.getBean(AccountJwtJwksPublicationRepository.class),
                materializer,
                context.getBean(AccountJwtJwksConfigMapClient.class),
                context.getBean(PlatformTransactionManager.class),
                new AccountJwtJwksPrepublicationService.MountedProjection(
                    privateMount,
                    Path.of("pending.key"),
                    publicMount,
                    Path.of("jwks.json"),
                    Path.of("jwt-generation.json"))));
    context.registerBean(
        "firstWalkControlUiSigner",
        AccountControlUiSignerOwner.class,
        () ->
            new AccountControlUiSignerOwner(
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                materializer,
                api,
                privateMount,
                publicMount));
    // The cluster's Redis names do not resolve here; the containers stand at other addresses.
    context.registerBean(
        "firstWalkCoordinationConnections",
        LettuceAccountCoordinationPinnedConnectionProvider.class,
        () -> connections(coordination, "account_coord_app"));
    context.registerBean(
        "firstWalkSignInLimits",
        AccountFirstWalkCredentialAbuse.class,
        () ->
            new AccountFirstWalkCredentialAbuse(
                connections(cache, "account_cache_app"),
                AccountFirstWalkMounts.key(
                    context.getBean(
                        net.firedevops.firemud.common.firstwalk.FirstWalkWorkload.class),
                    "account-abuse-hmac"),
                Clock.systemUTC()));
  }

  private static LettuceAccountCoordinationPinnedConnectionProvider connections(
      GenericContainer<?> redis, String user) {
    return new LettuceAccountCoordinationPinnedConnectionProvider(
        address(redis).withAuthentication(user, PASSWORD).build());
  }

  private static RedisURI.Builder address(GenericContainer<?> redis) {
    return RedisURI.Builder.redis(redis.getHost(), redis.getMappedPort(6379))
        .withTimeout(Duration.ofSeconds(5));
  }

  /** Exactly the commands the install tool grants. */
  private static void users() {
    acl(
        coordination,
        "account_coord_app",
        "~session:auth:*",
        "+hello +ping +client|setinfo +acl|whoami +info");
    acl(
        cache,
        "account_cache_app",
        "~ratelimit:account-credential:v1:*",
        "+hello +ping +client|setinfo +acl|whoami +script|load +evalsha +info +time +dbsize"
            + " +strlen +get +set +memory|usage +del +pexpiretime");
  }

  private static void acl(GenericContainer<?> redis, String user, String keys, String commands) {
    var arguments = new ArrayList<>(List.of("redis-cli", "ACL", "SETUSER", user, "reset", "on"));
    arguments.addAll(List.of(">" + PASSWORD, keys));
    arguments.addAll(List.of(commands.split(" ")));
    try {
      assertThat(redis.execInContainer(arguments.toArray(String[]::new)).getStdout().strip())
          .isEqualTo("OK");
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static String runId() {
    var client = RedisClient.create(address(coordination).build());
    try (var connection = client.connect()) {
      return connection
          .sync()
          .info("server")
          .lines()
          .filter(line -> line.startsWith("run_id:"))
          .map(line -> line.substring("run_id:".length()))
          .findFirst()
          .orElseThrow();
    } finally {
      client.shutdown();
    }
  }

  private static java.sql.Connection installerConnection() throws Exception {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  /** The exact exclusive lock the install tool takes before it touches redis-coord. */
  private static boolean lock(java.sql.Connection installer) throws Exception {
    try (var statement = installer.createStatement();
        var result =
            statement.executeQuery(
                "SELECT pg_try_advisory_lock(hashtextextended("
                    + "'firemud-first-walk-account-coordination/"
                    + AccountFirstWalkTestInstall.BINDING_ID
                    + "', 0))")) {
      return result.next() && result.getBoolean(1);
    }
  }

  private static boolean installerCanReset() throws Exception {
    try (var installer = installerConnection()) {
      boolean locked = lock(installer);
      unlock(installer);
      return locked;
    }
  }

  /** Closing alone frees the lock only once PostgreSQL has ended that session. */
  private static void unlock(java.sql.Connection installer) throws Exception {
    try (var statement = installer.createStatement()) {
      statement.execute("SELECT pg_advisory_unlock_all()");
    }
  }

  private void restart() {
    stopRunning();
    start();
  }

  private void stopRunning() {
    running.close();
    running = null;
  }

  private void refuses(String reason) {
    assertThatThrownBy(this::start).rootCause().hasMessageContaining(reason);
    assertThat(listening()).isEmpty();
  }

  private Status health() {
    var health = running.getBean("firstWalkHealthIndicator", HealthIndicator.class).health();
    return Objects.requireNonNull(health).getStatus();
  }

  private void awaitServing() throws Exception {
    var deadline = System.nanoTime() + 20_000_000_000L;
    while (health() != Status.UP && System.nanoTime() < deadline) Thread.sleep(200);
    assertThat(health()).isEqualTo(Status.UP);
    assertThat(listening()).hasSize(PORTS.length);
  }

  private static List<Integer> listening() {
    var found = new ArrayList<Integer>();
    for (var port : PORTS) {
      try (var socket = new Socket()) {
        socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
        found.add(port);
      } catch (IOException closed) {
        // Not listening.
      }
    }
    return found;
  }

  private static String anotherKeyUnderTheSameKid(String bundle) throws Exception {
    var json = JsonMapper.builder().build();
    var changed = (ObjectNode) json.readTree(bundle);
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(3072);
    changed.put(
        "privateKeyPkcs8",
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(generator.generateKeyPair().getPrivate().getEncoded()));
    return json.writeValueAsString(changed);
  }

  private static String spki(String certificate) throws Exception {
    try (var input = Files.newInputStream(Path.of(certificate))) {
      var key = CertificateFactory.getInstance("X.509").generateCertificate(input).getPublicKey();
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(key.getEncoded()));
    }
  }

  /** Keeps other tests' configuration classes out of the component scan. */
  private static final class ProductionClassesOnly extends TypeExcludeFilter {
    @Override
    public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
      var location = reader.getResource().getURL().toString();
      return !location.contains("/classes/java/main/") && !location.contains(".jar!");
    }
  }
}
