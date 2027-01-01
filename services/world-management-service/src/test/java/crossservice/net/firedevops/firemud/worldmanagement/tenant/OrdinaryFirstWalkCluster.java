package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Deadline;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import net.firedevops.firemud.account.v1.DevHumanAssignPreseededRequest;
import net.firedevops.firemud.account.v1.DevHumanAuthoringOperatorServiceGrpc;
import net.firedevops.firemud.account.v1.DevHumanReadPreseededReceiptRequest;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseCacheFixture;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiOriginalOrderFixture;
import net.firedevops.firemud.accountservice.service.session.AccountFirstWalkApplicationFixture;
import net.firedevops.firemud.accountservice.service.session.AccountFirstWalkApplicationFixture.Player;
import net.firedevops.firemud.accountservice.service.session.AccountFirstWalkTestInstall;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.security.AccountPublicJwksReadClient;
import net.firedevops.firemud.common.security.FirstWalkPublicJwksMount;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.entitymanagement.EntityManagementServiceApplication;
import net.firedevops.firemud.gamelogic.GameLogicServiceApplication;
import net.firedevops.firemud.gamesession.GameSessionServiceApplication;
import net.firedevops.firemud.gamesession.repository.GameInstanceRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerBootstrap;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountInitialBarrierRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution;
import net.firedevops.firemud.gamesession.v1.AssignPreseededOperationRequest;
import net.firedevops.firemud.gamesession.v1.OrdinaryDevAssignmentOperatorServiceGrpc;
import net.firedevops.firemud.springcloudgateway.SpringCloudGatewayApplication;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenAdmissionMonitor;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.worldmanagement.WorldManagementServiceApplication;
import net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.Database;
import net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.PublishedWorld;
import org.jooq.DSLContext;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.http.client.ReactorResourceFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The five services a player reaches after the launch, each started as its real Spring application
 * from its production settings and the {@code playable-dev} switches, on the databases of the
 * launch. They find each other by their cluster names over mutual TLS. {@link #withBrowser} adds
 * the real Gateway in front of them for players who come over the public WebSocket.
 */
final class OrdinaryFirstWalkCluster implements AutoCloseable {
  static final String ACCOUNT = "account-service";
  static final String GAME_SESSION = "game-session-service";
  static final String GAME_LOGIC = "game-logic-service";
  static final String ENTITY = "entity-management-service";
  static final String WORLD = "world-management-service";
  private static final String ENTITY_SCHEMA = "entity_management_service";
  private static final String LOGIC_SCHEMA = "game_logic_service";
  private static final String GATEWAY_SCHEMA = "spring_cloud_gateway";
  static final String GAME_DESIGN = "game-design-service";
  static final String GATEWAY = "spring-cloud-gateway";
  private static final String NAMESPACE = FirstWalkWorkload.NAMESPACE;
  private static final String COORDINATION_USER = "gamesession_coord_app";
  private static final String GATEWAY_USER = GatewayConnectTokenReplayContract.PRINCIPAL;
  private static final int REDIS_TLS_PORT = 6380;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * One CA for every workload, as the installation has; Redis needs it when its container starts.
   */
  static final LoopbackMtlsTestPki.Pki PKI = pki();

  private final Deque<AutoCloseable> opened = new ArrayDeque<>();
  private final Path directory;
  private final Database world;
  private final Database gameSession;
  private final Database entity;
  private final PostgreSQLContainer<?> worldPostgres;
  private final PostgreSQLContainer<?> gameSessionPostgres;
  private final PostgreSQLContainer<?> accountPostgres;
  private final GenericContainer<?> coordination;
  private final PublishedWorld published;
  private final AccountFirstWalkApplicationFixture accounts;
  private final Map<String, String> passwords =
      Map.of(
          "account_coord_app",
          UUID.randomUUID().toString(),
          COORDINATION_USER,
          UUID.randomUUID().toString(),
          "account_cache_app",
          UUID.randomUUID().toString(),
          GATEWAY_USER,
          UUID.randomUUID().toString());
  private final String cachePort;
  private KeyPair connectContextKeys;
  private ConfigurableApplicationContext gateway;
  private ConfigurableApplicationContext account;
  private FirstWalkTestInstall accountInstall;
  private FirstWalkTestInstall sessionInstall;
  private ConfigurableApplicationContext session;
  private ConfigurableApplicationContext entityService;
  private String creatorCode;
  private int registrations;

  OrdinaryFirstWalkCluster(
      Path directory,
      Database world,
      Database gameSession,
      Database entity,
      PostgreSQLContainer<?> worldPostgres,
      PostgreSQLContainer<?> gameSessionPostgres,
      PostgreSQLContainer<?> accountPostgres,
      GenericContainer<?> coordination,
      PublishedWorld published,
      AccountControlUiOriginalOrderFixture original)
      throws Exception {
    this.directory = Files.createDirectories(directory).toRealPath();
    this.world = world;
    this.gameSession = gameSession;
    this.entity = entity;
    this.worldPostgres = worldPostgres;
    this.gameSessionPostgres = gameSessionPostgres;
    this.accountPostgres = accountPostgres;
    this.coordination = coordination;
    this.published = published;
    accounts = new AccountFirstWalkApplicationFixture(original);
    try {
      trustWorkloadCa();
      FirstWalkClusterNames.useForRedis();
      var cache = open(cache());
      cache.start();
      cachePort = Integer.toString(cache.getMappedPort(6379));
      for (var line : resource("/first-walk-coordination-users.acl").lines().toList()) {
        user(line.contains("account_cache_app") ? cache : coordination, line);
      }
      open(
          new FirstWalkInitialAccountSigner(
              Files.createDirectories(this.directory.resolve("session/mount/issuer-observer"))));
    } catch (Exception | Error failure) {
      close();
      throw failure;
    }
  }

  /** A Redis container option set that also serves TLS under the cluster's name and port. */
  static <T extends GenericContainer<?>> T tls(T redis, String name) {
    redis.setPortBindings(
        List.of(FirstWalkClusterNames.address(name) + ":" + REDIS_TLS_PORT + ":" + REDIS_TLS_PORT));
    // The default wait would look for the TLS port on localhost.
    redis.waitingFor(Wait.forLogMessage(".*Ready to accept connections tls.*", 1));
    var identity = PKI.identity(name);
    try {
      redis
          .withCopyToContainer(pem("CERTIFICATE", PKI.caCertificate().getEncoded()), "/tls/ca.crt")
          .withCopyToContainer(
              pem("CERTIFICATE", identity.certificate().getEncoded()), "/tls/tls.crt")
          .withCopyToContainer(
              pem("PRIVATE KEY", identity.privateKey().getEncoded()), "/tls/tls.key");
    } catch (java.security.cert.CertificateEncodingException impossible) {
      throw new IllegalStateException(impossible);
    }
    return redis;
  }

  static String[] redisCommand(String... settings) {
    var command =
        new ArrayList<>(
            List.of(
                "redis-server",
                "--tls-port",
                "6380",
                "--tls-cert-file",
                "/tls/tls.crt",
                "--tls-key-file",
                "/tls/tls.key",
                "--tls-ca-cert-file",
                "/tls/ca.crt",
                "--tls-auth-clients",
                "no",
                "--bind",
                "0.0.0.0",
                "--protected-mode",
                "no"));
    command.addAll(List.of(settings));
    return command.toArray(String[]::new);
  }

  private static GenericContainer<?> cache() {
    return tls(
        new GenericContainer<>(AccountCredentialAbuseCacheFixture.QUALIFIED_REDIS_IMAGE)
            .withExposedPorts(6379)
            .withCommand(
                redisCommand(
                    "--save", "", "--maxmemory", "64mb", "--maxmemory-policy", "allkeys-lru")),
        "redis-cache");
  }

  /** Game Design's listener for launch and policy reads, with controlled answers. */
  void answerForGameDesign(List<ServerServiceDefinition> answers) throws Exception {
    var identity = PKI.identity(GAME_DESIGN);
    var builder =
        NettyServerBuilder.forAddress(
                new InetSocketAddress("127.0.0.1", FirstWalkPorts.GAME_DESIGN_LAUNCH_READ))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                    .trustManager(PKI.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build());
    for (var answer : answers) {
      builder.addService(ServerInterceptors.intercept(answer, new GrpcPeerIdentityInterceptor()));
    }
    var server = builder.build().start();
    opened.push(() -> {
      server.shutdownNow();
      assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    });
  }

  /**
   * Also opens the browser connection: its switch on all three services and the key that signs
   * Gateway's connect context. Call it before {@link #start}.
   */
  OrdinaryFirstWalkCluster withBrowser() throws Exception {
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(3072);
    connectContextKeys = generator.generateKeyPair();
    return this;
  }

  /** Starts everything in the order an installation needs: Game Session reads Account's keys. */
  void start() throws Exception {
    migrateEmptyLegacyBindings();
    register();
    start(
        WORLD,
        WorldManagementServiceApplication.class,
        worldInstall(),
        worldPostgres,
        world.schema());
    var install =
        AccountFirstWalkTestInstall.complete(
            FirstWalkTestInstall.create(directory.resolve("account"), PKI, ACCOUNT));
    accountInstall = install;
    install.write("account-coordination/password", passwords.get("account_coord_app"));
    install.write("account-abuse-cache/password", passwords.get("account_cache_app"));
    install.write(
        "coordination-binding/binding.json",
        "{\"schema\":\"firemud-first-walk-coordination-binding/v1\",\"bindingId\":\""
            + storageDigest(cohort())
            + "\",\"fence\":1,\"primaryRunId\":\""
            + info().get("run_id")
            + "\"}");
    install.set("firemud.first-walk.coordination-binding-id", storageDigest(cohort()));
    install.set(
        "firemud.account.gameplay-login.coordination.uri",
        "rediss://account_coord_app:"
            + passwords.get("account_coord_app")
            + "@"
            + FirstWalkClusterNames.host("redis-coord")
            + ":6380/0");
    browser(install);
    var arguments = arguments(ACCOUNT, install, accountPostgres, accounts.schema());
    arguments.add("--firemud.services.game-session-service=" + ordinary(GAME_SESSION));
    account = open(accounts.start(new ProductionClassesOnly(), arguments));
    accounts.provisionDemo(account);
    accounts.retainAuthoring(
        account,
        published.source(),
        published.version().canonicalVersionId(),
        published.version().gameDesignVersionId(),
        published.intake().intakeRequestId());
    FirstWalkPublicJwksMount.project(publicJwks(), accounts.publicJwks());
    startEntity();
    start(
        GAME_LOGIC,
        GameLogicServiceApplication.class,
        FirstWalkTestInstall.create(directory.resolve("logic"), PKI, GAME_LOGIC),
        worldPostgres,
        LOGIC_SCHEMA);
    startGameSession();
    if (connectContextKeys != null) startGateway();
  }

  void startEntity() throws Exception {
    entityService =
        start(
            ENTITY,
            EntityManagementServiceApplication.class,
            FirstWalkTestInstall.create(directory.resolve("entity"), PKI, ENTITY),
            worldPostgres,
            entity.schema());
  }

  void stopEntity() {
    opened.remove(entityService);
    entityService.close();
  }

  private void browser(FirstWalkTestInstall install) {
    if (connectContextKeys != null) install.set("firemud.first-walk.browser.enabled", "true");
  }

  /** The real Gateway, then the operator's step after every new Coordination Redis. */
  private void startGateway() throws Exception {
    FirstWalkClusterNames.useForGateway();
    var install = FirstWalkTestInstall.create(directory.resolve("gateway"), PKI, GATEWAY);
    browser(install);
    install.write("gateway-coordination/username", GATEWAY_USER);
    install.write("gateway-coordination/password", passwords.get(GATEWAY_USER));
    install.write(
        "gateway-coordination/ca.crt", Files.readString(Path.of(install.tls().getCaCert())));
    install.write(
        "connect-context-signing/private.pem",
        pemText("PRIVATE KEY", connectContextKeys.getPrivate().getEncoded()));
    install.set("firemud.first-walk.browser.origins", OrdinaryFirstWalkBrowser.ORIGIN);
    install.set("firemud.gateway.replay-domain", GatewayConnectTokenReplayContract.REPLAY_DOMAIN);
    install.set("firemud.services.account-service", ordinary(ACCOUNT));
    install.set("FIREMUD_GATEWAY_ROUTE_ACCOUNT_URI", "http://localhost:" + publicPort(account));
    install.set("spring.data.redis.host", "localhost");
    install.set("spring.data.redis.port", cachePort);
    var tls = install.tls();
    var bridge = "firemud.gateway.gameplay.bridge.";
    install.set(
        bridge + "authenticated-upstream-url",
        "wss://" + FirstWalkClusterNames.host(GAME_SESSION) + ":8444/ws/game/tcp");
    install.set(bridge + "tls.cert-chain", tls.getCertChain());
    install.set(bridge + "tls.private-key", tls.getPrivateKey());
    install.set(bridge + "tls.ca-cert", tls.getCaCert());
    var telnet = "firemud.gateway.tcp-proxy-listener.";
    install.set(telnet + "enabled", "true");
    install.set(telnet + "bind-address", FirstWalkClusterNames.address(GATEWAY));
    install.set(telnet + "certificate-chain-path", tls.getCertChain());
    install.set(telnet + "private-key-path", tls.getPrivateKey());
    install.set(telnet + "trusted-client-ca-path", tls.getCaCert());
    install.set(telnet + "environment", "local-dev");
    install.set(telnet + "trust-profile", "production_uri");
    install.set(
        telnet + "production-uri.uri-san", "spiffe://firemud/ns/playable-dev/sa/tcp-proxy-service");
    gateway =
        start(GATEWAY, SpringCloudGatewayApplication.class, install, worldPostgres, GATEWAY_SCHEMA);
    var replay = gateway.getBean(ConnectTokenReplayOwner.class);
    var quarantined = replay.observe();
    TimeUnit.MILLISECONDS.sleep(
        Math.max(0L, quarantined.quarantineUntilMillis() - System.currentTimeMillis()) + 500L);
    replay.reopen(quarantined.replayAdmissionFence(), UUID.randomUUID());
  }

  /** One player's {@code /play} page, signed in through Gateway's public port. */
  OrdinaryFirstWalkBrowser browser(Player player, String password) throws Exception {
    return new OrdinaryFirstWalkBrowser(publicPort(gateway), player, password);
  }

  private static int publicPort(ConfigurableApplicationContext service) {
    return Objects.requireNonNull(((WebServerApplicationContext) service).getWebServer()).getPort();
  }

  private void startGameSession() throws Exception {
    var install = FirstWalkTestInstall.create(directory.resolve("session"), PKI, GAME_SESSION);
    sessionInstall = install;
    var cohort = cohort();
    install.write("pod/uid", cohort.at("/gameSession/podUid").textValue());
    install.write("game-session-coordination/username", COORDINATION_USER);
    install.write("game-session-coordination/password", passwords.get(COORDINATION_USER));
    install.write(
        "game-session-coordination/ca.crt", Files.readString(Path.of(install.tls().getCaCert())));
    install.set("firemud.first-walk.coordination-binding-id", storageDigest(cohort));
    for (var name :
        List.of(
            "firemud.game-session.ordinary-first-walk-admission.enabled",
            "firemud.game-session.authenticated-gameplay.enabled",
            "firemud.game-session.admitted-teardown.enabled",
            "firemud.game-session.account-public-jwks.enabled",
            "firemud.canonical-gameplay-roster-owner-read.enabled",
            "firemud.canonical-game-instance-launch-association-owner-read.enabled",
            "firemud.gameplay.authenticated-listener.enabled")) {
      install.set(name, "true");
    }
    install.set("firemud.game-session.account-public-jwks.maximum-cache-age-millis", "60000");
    install.set("firemud.services.account-service", ordinary(ACCOUNT));
    install.set("firemud.services.game-logic-service", ordinary(GAME_LOGIC));
    install.set("firemud.services.automation-scripting-service", ordinary("automation-scripting"));
    browser(install);
    if (connectContextKeys != null) {
      install.write(
          "connect-context-verification/public.pem",
          pemText("PUBLIC KEY", connectContextKeys.getPublic().getEncoded()));
    }
    session =
        start(
            GAME_SESSION,
            GameSessionServiceApplication.class,
            install,
            gameSessionPostgres,
            gameSession.schema());
  }

  /** What the installation's fenced migration step leaves behind for an empty database. */
  private void migrateEmptyLegacyBindings() {
    gameSession
        .dsl()
        .transaction(configuration -> {
          configuration
              .dsl()
              .execute(
                  "UPDATE game_session_canonical_binding_inventory_clock SET inventory_revision = 1"
                      + " WHERE singleton_id = 1 AND inventory_revision = 0");
          configuration
              .dsl()
              .execute(
                  "UPDATE game_session_canonical_binding_legacy_disposition SET"
                      + " disposition_state = 'VERIFIED', cohort_id = gen_random_uuid(),"
                      + " owner_operation_id = gen_random_uuid(),"
                      + " legacy_writer_fence = gen_random_uuid(), source_snapshot_revision = 1,"
                      + " canonical_inventory_revision = 1, namespace_index_readback_revision = 1,"
                      + " evidence_digest = 'sha256:"
                      + "0".repeat(64)
                      + "' WHERE singleton_id = 1 AND disposition_state = 'REQUIRED'");
        });
  }

  /** The launch's last step, by the owner that the install tool's launch call runs. */
  void openIssuer() {
    var deadline = Deadline.after(15, TimeUnit.SECONDS);
    session
        .getBean(OrdinaryFirstWalkIssuerBootstrap.class)
        .ensureOpen(
            session
                .getBean(GrpcFirstWalkIssuerCohortSourceClient.class)
                .readCurrent(UUID.randomUUID(), deadline)
                .request()
                .identity());
  }

  /** How many instances the older numeric tick would run; a launched world is not one of them. */
  int numericTickInstances() {
    return session.getBean(GameInstanceRepository.class).findRunningForNumericTick().size();
  }

  private Path publicJwks() {
    return directory.resolve("session/jwks");
  }

  /** Ends the Game Session process and starts a new Pod, which the installer registers again. */
  void restartGameSession() throws Exception {
    opened.remove(session);
    session.close();
    register();
    startGameSession();
  }

  /**
   * The fixture allows three players at once, and a player who left holds a place until cleanup.
   */
  void awaitFreePlace() throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    while (account
            .getBean(DSLContext.class)
            .fetchSingle(
                "SELECT held_units + used_units FROM account_tenant_capacity_usage"
                    + " WHERE owner_service = 'game-session-service'")
            .get(0, Long.class)
        >= 3) {
      assertThat(System.nanoTime()).as("a place for one more player").isLessThan(end);
      TimeUnit.MILLISECONDS.sleep(250);
    }
  }

  /** What the install tool registers: this Redis, these scripts and one new Game Session Pod. */
  private void register() throws Exception {
    var current = world.firstWalk().readLatest();
    if (current.isPresent() && !current.get().revoked()) {
      world
          .firstWalk()
          .revoke(current.get().identity().revision(), current.get().identity().digest());
    }
    var artifact =
        (ObjectNode)
            JSON.readTree(
                WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest
                    .firstWalkArtifact(UUID.randomUUID()));
    var cohort = (ObjectNode) artifact.get("issuerCohort");
    var info = info();
    var primary = (ObjectNode) cohort.at("/redis/redis-coord");
    for (var field :
        Map.of("runId", "run_id", "redisBuildId", "redis_build_id", "redisVersion", "redis_version")
            .entrySet()) {
      primary.put(field.getKey(), info.get(field.getValue()));
    }
    script(
        cohort,
        "installedScript",
        CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution.DESCRIPTOR_PATH,
        CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution.RESOURCE_PATH);
    script(
        cohort,
        "installedInitialScript",
        CanonicalGameplayAccountInitialBarrierRedisScriptContribution.DESCRIPTOR_PATH,
        CanonicalGameplayAccountInitialBarrierRedisScriptContribution.RESOURCE_PATH);
    var pod = String.format("00000000-0000-0000-0000-0000000000%02x", 0xc8 + ++registrations);
    ((ObjectNode) cohort.get("gameSession")).put("podUid", pod);
    ((ObjectNode) cohort.get("gameSession")).put("containerId", "containerd://" + sha256(pod));
    world.firstWalk().register(canonical(artifact));
  }

  private JsonNode cohort() {
    return JSON.readTree(world.firstWalk().current().artifact().exactBytes()).get("issuerCohort");
  }

  /** The installer's stable name of this Coordination storage. */
  private static String storageDigest(JsonNode cohort) {
    var root = JsonNodeFactory.instance.objectNode();
    root.put("schema", "firemud-first-walk-storage-incarnation/v1");
    root.set("namespaceUid", cohort.at("/scope/namespaceUid"));
    for (var name : List.of("layout", "installedScript", "installedInitialScript")) {
      root.set(name, cohort.get(name));
    }
    for (var name : List.of("redis-coord", "redis-coord-replica")) {
      var member = cohort.get("redis").get(name);
      var stable = root.putObject(member.get("role").textValue());
      for (var field : List.of("nodeUid", "pvUid", "pvcUid", "redisBuildId", "redisVersion")) {
        stable.set(field, member.get(field));
      }
    }
    return "sha256:" + sha256(canonical(root));
  }

  private FirstWalkTestInstall worldInstall() throws Exception {
    var scope = cohort().get("scope");
    var source = published.source();
    var target = JsonNodeFactory.instance.objectNode();
    target.put("schema", "firemud-first-walk-authored-target/v2");
    target.setAll((ObjectNode) scope);
    target.put("tenantId", source.canonicalTenantId().toString());
    target.put("versionId", published.version().canonicalVersionId().toString());
    target.put("gameDesignVersionRowId", published.version().gameDesignVersionId());
    target.put("tenantSlug", source.tenantSlug());
    target.put("worldSlug", source.worldSlug());
    target.put("realmSlug", source.worldSlug());
    target.put("sourceOperationId", source.operationId().toString());
    target.put("sourceEvidenceDigest", source.evidenceDigest());
    target.put("initialReceiptDigest", "sha256:" + "b".repeat(64));
    var artifact = JSON.readTree(world.firstWalk().current().artifact().exactBytes());
    var install =
        FirstWalkTestInstall.create(directory.resolve("world"), PKI, WORLD)
            .target(new String(canonical(target), StandardCharsets.UTF_8))
            .set("firemud.first-walk.cluster-uid", scope.get("clusterUid").textValue())
            .set("firemud.first-walk.namespace-uid", scope.get("namespaceUid").textValue())
            .set("firemud.first-walk.generation", scope.get("generation").textValue())
            .set(
                "firemud.first-walk.world-deployment-uid",
                artifact.at("/worldProcess/deploymentUid").textValue())
            .set(
                "firemud.first-walk.world-image",
                "registry/world-management-service@"
                    + artifact.at("/worldProcess/imageDigest").textValue());
    install.write("pod/uid", artifact.at("/worldProcess/podUid").textValue());
    return install;
  }

  private ConfigurableApplicationContext start(
      String service,
      Class<?> application,
      FirstWalkTestInstall install,
      PostgreSQLContainer<?> postgres,
      String schema)
      throws Exception {
    return open(
        new SpringApplicationBuilder(application)
            .initializers(context -> {
              var beans = (GenericApplicationContext) context;
              beans
                  .getBeanFactory()
                  .registerSingleton("productionClassesOnly", new ProductionClassesOnly());
              if (connectContextKeys != null
                  && (GAME_SESSION.equals(service) || ENTITY.equals(service))) {
                // These applications restart independently. Closing either must not stop Gateway's
                // HTTP threads just because the test runs all three in one JVM.
                beans.registerBean(
                    ReactorResourceFactory.class,
                    () -> {
                      var resources = new ReactorResourceFactory();
                      resources.setUseGlobalResources(false);
                      return resources;
                    });
              }
              if (GAME_SESSION.equals(service)) {
                FirstWalkPublicJwksMount.use(beans, publicJwks(), NAMESPACE);
              }
              if (GATEWAY.equals(service)) keysForGateway(beans);
            })
            .run(arguments(service, install, postgres, schema).toArray(String[]::new)));
  }

  /** Gateway's own monitor, reading Account's keys from the test's copy of the mount. */
  private void keysForGateway(GenericApplicationContext beans) {
    beans.registerBean(
        "connectTokenAdmissionMonitor",
        ConnectTokenAdmissionMonitor.class,
        () ->
            new ConnectTokenAdmissionMonitor(
                FirstWalkPublicJwksMount.source(
                    new AccountPublicJwksReadClient(
                        beans.getBean(ServiceEndpointsProperties.class),
                        beans.getBean(FirstWalkWorkload.class).tls(),
                        beans.getBean(GrpcChannelFactory.class),
                        NAMESPACE),
                    publicJwks(),
                    NAMESPACE),
                beans.getBean(ConnectTokenReplayOwner.class),
                beans.getBean(MeterRegistry.class),
                Clock.systemUTC()),
        definition -> definition.setInitMethodName("start"));
  }

  /** The service's own production settings, plus what its Deployment sets in this overlay. */
  private List<String> arguments(
      String service,
      FirstWalkTestInstall install,
      PostgreSQLContainer<?> postgres,
      String schema) {
    var resources = repositoryRoot().resolve("services/" + service + "/src/main/resources");
    var arguments = new ArrayList<String>();
    install.register((name, value) -> arguments.add("--" + name + "=" + value.get()));
    arguments.addAll(
        List.of(
            "--spring.config.location=file:" + resources + "/",
            "--spring.profiles.active=prod",
            "--spring.main.allow-bean-definition-overriding="
                + Set.of(ACCOUNT, GAME_SESSION, GATEWAY).contains(service),
            "--spring.main.banner-mode=off",
            "--server.port=0",
            "--spring.grpc.server.host=" + FirstWalkClusterNames.address(service),
            "--management.endpoint.health.show-components=always",
            "--firemud.auth.jwt-process-local=true",
            "--firemud.postgres.host=" + postgres.getHost(),
            "--firemud.postgres.port=" + postgres.getMappedPort(5432),
            "--firemud.postgres.database=" + postgres.getDatabaseName(),
            "--firemud.postgres.username=" + postgres.getUsername(),
            "--firemud.postgres.password=" + postgres.getPassword(),
            "--firemud.postgres.schema=" + schema,
            "--SERVICE_SCHEMA=" + schema,
            "--spring.flyway.table=flyway_schema_history",
            "--spring.flyway.locations=filesystem:"
                + resources.resolve("db/migration")
                + ",filesystem:"
                + repositoryRoot()
                    .resolve("services/common-saga/src/main/resources/db/migration/saga"),
            "--otel.endpoint=disabled",
            "--firemud.redis.cache.host=localhost",
            "--firemud.redis.cache.port=" + cachePort,
            "--firemud.redis.coord.host=" + coordination.getHost(),
            "--firemud.redis.coord.port=" + coordination.getMappedPort(6379)));
    var coordinationUser =
        Map.of(ACCOUNT, "account_coord_app", GAME_SESSION, COORDINATION_USER).get(service);
    if (coordinationUser != null) {
      arguments.add("--firemud.redis.coord.username=" + coordinationUser);
      arguments.add("--firemud.redis.coord.password=" + passwords.get(coordinationUser));
    }
    return arguments;
  }

  AccountFirstWalkApplicationFixture accounts() {
    return accounts;
  }

  /** What Account answered when the creator asked for a player's character. */
  enum Ordered {
    ASSIGNED,
    PLAYER_NOT_ELIGIBLE,
    NAME_TAKEN
  }

  /**
   * The install tool's own calls: the creator signs in to Account and orders the character for a
   * separate player, Game Session carries the order out through Entity, and Account's settled
   * receipt is read back. Every owner and every hop between them is real.
   */
  Ordered assign(UUID operation, UUID player, String name) throws Exception {
    var channels = new GrpcChannelFactory();
    var toAccount =
        channels.buildChannel(
            "localhost:" + FirstWalkPorts.ACCOUNT_OPERATOR,
            FirstWalkPorts.ACCOUNT_OPERATOR,
            accountInstall.operator(directory.resolve("operator")),
            false);
    var toGameSession =
        channels.buildChannel(
            "localhost:" + FirstWalkPorts.GAME_SESSION_ASSIGNMENT_OPERATOR,
            FirstWalkPorts.GAME_SESSION_ASSIGNMENT_OPERATOR,
            sessionInstall.operator(directory.resolve("operator")),
            false);
    try {
      var authoring =
          DevHumanAuthoringOperatorServiceGrpc.newBlockingStub(toAccount)
              .withDeadlineAfter(60, TimeUnit.SECONDS);
      if (creatorCode == null) {
        creatorCode = UUID.randomUUID().toString();
        accounts.oneTimeCode(creatorCode);
      }
      var ordered =
          authoring.assignPreseeded(
              DevHumanAssignPreseededRequest.newBuilder()
                  .addSchemaVersion(1)
                  .addOperatorOperationId(operation.toString())
                  .addCharacterName(name)
                  .addPrimaryEmail(accounts.creator().email())
                  .addPrimarySecret(creatorCode)
                  .addPlayerAccountId(player.toString())
                  .build());
      assertThat(ordered.getOperatorOperationIdList()).containsExactly(operation.toString());
      if (ordered.getRefusalCount() > 0) {
        assertThat(ordered.getRefusalCount()).isOne();
        assertThat(ordered.getOutcomeCount()).isZero();
        // Nobody signed in, so the code stays usable.
        return Ordered.valueOf(ordered.getRefusal(0).name());
      }
      assertThat(ordered.getOutcomeList()).containsExactly("HELD");
      creatorCode = null;
      var done =
          OrdinaryDevAssignmentOperatorServiceGrpc.newBlockingStub(toGameSession)
              .withDeadlineAfter(60, TimeUnit.SECONDS)
              .assignPreseededOperation(
                  AssignPreseededOperationRequest.newBuilder()
                      .addSchemaVersion(1)
                      .addOperatorOperationId(operation.toString())
                      .build());
      var settled =
          authoring
              .withDeadlineAfter(60, TimeUnit.SECONDS)
              .readPreseededReceipt(
                  DevHumanReadPreseededReceiptRequest.newBuilder()
                      .addSchemaVersion(1)
                      .addOperatorOperationId(operation.toString())
                      .build());
      assertThat(settled.getOutcomeList()).containsExactly("COMMITTED");
      assertThat(settled.getCommittedReceiptDigestList())
          .containsExactly(done.getCommittedReceiptDigest());
      assertThat(settled.getCommittedReceipt(0)).isEqualTo(done.getCommittedReceipt());
      return Ordered.ASSIGNED;
    } finally {
      toAccount.shutdownNow();
      toGameSession.shutdownNow();
    }
  }

  /**
   * One player's connection to Game Session's own authenticated listener, as the Gateway opens it
   * for Telnet. The Gateway and the TCP proxy in front of it are the only missing hops.
   */
  Connection connect() throws Exception {
    var context = SSLContext.getInstance("TLS");
    context.init(
        PKI.keyManagerFactory(PKI.identity(GATEWAY)).getKeyManagers(),
        PKI.trustManagerFactory().getTrustManagers(),
        null);
    return new Connection(
        HttpClient.newBuilder().sslContext(context).build(),
        URI.create("wss://" + FirstWalkClusterNames.host(GAME_SESSION) + ":8444/ws/game/tcp"),
        List.of(
            "X-Client-IP",
            "192.0.2.42",
            "X-Proxy-Connection-Id",
            UUID.randomUUID().toString(),
            "X-Firemud-Connection-Mode",
            "trusted_tcp_proxy"));
  }

  static final class Connection implements AutoCloseable, WebSocket.Listener {
    private final HttpClient client;
    private final WebSocket socket;
    private final LinkedBlockingQueue<String> replies = new LinkedBlockingQueue<>();
    private final StringBuilder partial = new StringBuilder();
    private final CompletableFuture<Integer> closed = new CompletableFuture<>();

    /**
     * @param headers names and values in turn
     */
    Connection(HttpClient client, URI address, List<String> headers, String... subProtocols) {
      this.client = client;
      var opening = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10));
      for (int i = 0; i < headers.size(); i += 2)
        opening.header(headers.get(i), headers.get(i + 1));
      if (subProtocols.length > 0)
        opening.subprotocols(
            subProtocols[0], Arrays.copyOfRange(subProtocols, 1, subProtocols.length));
      try {
        socket = opening.buildAsync(address, this).join();
      } catch (RuntimeException refused) {
        client.shutdownNow();
        throw refused;
      }
    }

    /** Types one line and returns what the player reads. */
    String type(String line) throws Exception {
      assertThat(replies).as("unread replies").isEmpty();
      socket.sendText(line, true).join();
      var reply = replies.poll(40, TimeUnit.SECONDS);
      assertThat(reply).as("reply to %s, closed %s", line.split(" ")[0], closed).isNotNull();
      return reply;
    }

    /** Types one line without waiting. Read the answer with {@link #next}. */
    void send(String line) {
      socket.sendText(line, true).join();
    }

    /** The next thing this player reads, or null if there is none within {@code nanos}. */
    String next(long nanos) throws InterruptedException {
      return replies.poll(nanos, TimeUnit.NANOSECONDS);
    }

    boolean isClosed() {
      return closed.isDone();
    }

    @Override
    public CompletionStage<?> onText(WebSocket from, CharSequence data, boolean last) {
      partial.append(data);
      if (last) {
        replies.add(partial.toString());
        partial.setLength(0);
      }
      from.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket from, int status, String reason) {
      closed.complete(status);
      return null;
    }

    @Override
    public void onError(WebSocket from, Throwable failure) {
      closed.completeExceptionally(failure);
    }

    @Override
    public void close() {
      socket.abort();
      client.shutdownNow();
    }
  }

  private Map<String, String> info() throws Exception {
    var fields = new java.util.HashMap<String, String>();
    for (var line :
        coordination.execInContainer("redis-cli", "INFO", "server").getStdout().lines().toList()) {
      var split = line.strip().split(":", 2);
      if (split.length == 2) fields.put(split[0], split[1]);
    }
    return fields;
  }

  private void user(GenericContainer<?> redis, String line) throws Exception {
    // "%" stands for one lowercase hex digit, so the installer's exact patterns stay readable.
    var text = line.replace("%", "[0-9a-f]");
    var name = text.split(" ")[1];
    text = text.replace("PASSWORD_SHA256", sha256(passwords.get(name)));
    var command = new ArrayList<>(List.of("redis-cli", "ACL", "SETUSER"));
    int selectors = text.indexOf(" (");
    var root = selectors < 0 ? text : text.substring(0, selectors);
    command.addAll(Arrays.asList(root.split(" ")).subList(1, root.split(" ").length));
    if (selectors >= 0) {
      for (var selector : text.substring(selectors + 1).split("(?<=\\)) ")) command.add(selector);
    }
    var result = redis.execInContainer(command.toArray(String[]::new));
    assertThat(result.getStdout().strip()).as("ACL user %s", name).isEqualTo("OK");
  }

  private static void script(ObjectNode cohort, String field, String descriptor, String lua) {
    var value = (ObjectNode) cohort.get(field);
    value.put("descriptorSha256", sha256(bytes(descriptor)));
    value.put("scriptSha256", sha256(bytes("/" + lua)));
  }

  /** What the Redis CA mounted over the JVM's default trust does in every Pod of the cluster. */
  private void trustWorkloadCa() throws Exception {
    var password = "test-only-trust";
    var store = KeyStore.getInstance("PKCS12");
    store.load(null, null);
    store.setCertificateEntry("workload-ca", PKI.caCertificate());
    var file = directory.resolve("jssecacerts.p12");
    try (var output = Files.newOutputStream(file)) {
      store.store(output, password.toCharArray());
    }
    for (var setting :
        Map.of(
                "javax.net.ssl.trustStore",
                file.toString(),
                "javax.net.ssl.trustStorePassword",
                password,
                "javax.net.ssl.trustStoreType",
                "PKCS12")
            .entrySet()) {
      var before = System.setProperty(setting.getKey(), setting.getValue());
      opened.push(() -> {
        if (before == null) System.clearProperty(setting.getKey());
        else System.setProperty(setting.getKey(), before);
      });
    }
  }

  private <T extends AutoCloseable> T open(T resource) {
    opened.push(resource);
    return resource;
  }

  @Override
  public void close() throws Exception {
    // The next cluster is another installation. World, Game Session and Account get new schemas,
    // but these three have fixed names in a database that the next one uses too.
    for (var schema : List.of(ENTITY_SCHEMA, LOGIC_SCHEMA, GATEWAY_SCHEMA)) {
      opened.addLast(() -> world.dsl().execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE"));
    }
    // Coordination Redis must be empty too: the issuer refuses to open over what an earlier
    // installation left.
    opened.addLast(() -> {
      var emptied = coordination.execInContainer("redis-cli", "FLUSHALL");
      assertThat(emptied.getStdout().strip()).isEqualTo("OK");
    });
    Throwable failure = null;
    while (!opened.isEmpty()) {
      try {
        opened.pop().close();
      } catch (Exception | AssertionError closeFailure) {
        if (failure == null) failure = closeFailure;
        else failure.addSuppressed(closeFailure);
      }
    }
    if (failure instanceof AssertionError broken) throw broken;
    if (failure instanceof Exception broken) throw broken;
  }

  static String ordinary(String service) {
    return FirstWalkWorkload.endpoint(service, 6565);
  }

  private static LoopbackMtlsTestPki.Pki pki() {
    try {
      return LoopbackMtlsTestPki.createWorkloadsInProcess(
          "First walk workload CA",
          NAMESPACE,
          ACCOUNT,
          GAME_SESSION,
          GAME_LOGIC,
          ENTITY,
          WORLD,
          GAME_DESIGN,
          GATEWAY,
          "tcp-proxy-service",
          "redis-coord",
          "redis-cache");
    } catch (Exception failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static Transferable pem(String type, byte[] der) {
    return Transferable.of(pemText(type, der), 0644);
  }

  private static String pemText(String type, byte[] der) {
    return "-----BEGIN "
        + type
        + "-----\n"
        + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
        + "\n-----END "
        + type
        + "-----\n";
  }

  static byte[] canonical(JsonNode value) {
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (IOException impossible) {
      throw new UncheckedIOException(impossible);
    }
  }

  static String sha256(String text) {
    return sha256(text.getBytes(StandardCharsets.UTF_8));
  }

  static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static String resource(String name) {
    return new String(bytes(name), StandardCharsets.UTF_8);
  }

  private static byte[] bytes(String name) {
    try (var input = OrdinaryFirstWalkCluster.class.getResourceAsStream(name)) {
      assertThat(input).as("resource %s", name).isNotNull();
      return input.readAllBytes();
    } catch (IOException unreadable) {
      throw new UncheckedIOException(unreadable);
    }
  }

  private static Path repositoryRoot() {
    var current = Path.of("").toAbsolutePath();
    while (!Files.exists(current.resolve("settings.gradle.kts"))) {
      current = Objects.requireNonNull(current.getParent(), "No repository above the test");
    }
    return current;
  }

  /** Keeps the tests' own classes out of the applications' component scans. */
  static final class ProductionClassesOnly extends TypeExcludeFilter {
    @Override
    public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
      var location = reader.getResource().getURL().toString();
      return !location.contains("/classes/java/main/") && !location.contains(".jar!");
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ProductionClassesOnly;
    }

    @Override
    public int hashCode() {
      return ProductionClassesOnly.class.hashCode();
    }
  }
}
