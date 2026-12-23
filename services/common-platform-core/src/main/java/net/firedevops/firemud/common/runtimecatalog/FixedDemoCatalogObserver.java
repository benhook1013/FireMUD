package net.firedevops.firemud.common.runtimecatalog;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.BindableService;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Starts only a fixture workload's catalog RPC, without starting its application or writers. */
public final class FixedDemoCatalogObserver {
  private static final String ROOT = "/run/firemud-fixed-demo/";
  private static final int MAX_BINDING_BYTES = 8192;
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private static final Set<String> BINDING_FIELDS =
      Set.of(
          "schema",
          "runId",
          "workload",
          "namespace",
          "catalogRequestId",
          "database",
          "databaseId",
          "sqlSchema",
          "schemaId",
          "schemaOwnerId",
          "login",
          "loginId",
          "relationIds");
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private FixedDemoCatalogObserver() {}

  public static void serve(String workload, Function<Installation, BindableService> bind)
      throws IOException, InterruptedException {
    serveInstalled(workload, (installation, ignored) -> List.of(bind.apply(installation)), false);
  }

  /** The installed Entity observer can also read the committed actor receipts from its database. */
  public static void serveEntity(Function<Installation, List<BindableService>> bind)
      throws IOException, InterruptedException {
    serveInstalled(
        "entity-management-service", (installation, ignored) -> bind.apply(installation), false);
  }

  public static void serveEntity(BiFunction<Installation, String, List<BindableService>> bind)
      throws IOException, InterruptedException {
    serveInstalled(
        "entity-management-service",
        bind,
        "true".equals(System.getenv("FIREMUD_SMOKE_PRESEEDED_ACTOR_WRITER_ENABLED")));
  }

  private static void serveInstalled(
      String workload,
      BiFunction<Installation, String, List<BindableService>> bind,
      boolean pinActiveTrustRoot)
      throws IOException, InterruptedException {
    var installation = installation(workload, System.getenv());
    var ca = certificate("FIREMUD_GRPC_CA_CERT_PATH");
    var tls =
        GrpcSslContexts.forServer(
            certificate("FIREMUD_GRPC_CERT_CHAIN_PATH").toFile(),
            certificate("FIREMUD_GRPC_PRIVATE_KEY_PATH").toFile());
    String activeTrustRootFingerprint = null;
    if (pinActiveTrustRoot) {
      byte[] bytes =
          RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
              ca, 1024 * 1024, FixedDemoCatalogObserver::unavailable);
      activeTrustRootFingerprint = trustRootFingerprint(bytes);
      tls.trustManager(new ByteArrayInputStream(bytes));
    } else {
      tls.trustManager(ca.toFile());
    }
    var ssl = tls.clientAuth(ClientAuth.REQUIRE).build();
    var server = NettyServerBuilder.forPort(6565).sslContext(ssl);
    configureServer(server, bind.apply(installation, activeTrustRootFingerprint));
    var listener = server.build().start();
    var shutdown = new Thread(listener::shutdown, "fixed-demo-catalog-shutdown");
    Runtime.getRuntime().addShutdownHook(shutdown);
    try {
      listener.awaitTermination();
    } finally {
      listener.shutdownNow();
      listener.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  static void configureServer(NettyServerBuilder server, List<BindableService> owners) {
    var services =
        List.copyOf(owners).stream()
            .map(owner ->
                ServerInterceptors.interceptForward(
                    owner, new WorkloadOnly(), new GrpcPeerIdentityInterceptor()))
            .toList();
    GrpcRequestBytePolicy.configureFixedDemoObserver(server, services);
  }

  private static String trustRootFingerprint(byte[] pem) {
    try {
      var certificates =
          java.security.cert.CertificateFactory.getInstance("X.509")
              .generateCertificates(new ByteArrayInputStream(pem));
      if (certificates.size() != 1
          || !(certificates.iterator().next() instanceof java.security.cert.X509Certificate root)
          || root.getBasicConstraints() < 0) {
        throw unavailable();
      }
      root.checkValidity();
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(root.getEncoded()));
    } catch (java.security.GeneralSecurityException failure) {
      throw unavailable();
    }
  }

  static Installation installation(String expectedWorkload, Map<String, String> environment)
      throws IOException {
    if (!Set.of(
                "automation-scripting-service",
                "entity-management-service",
                "social-groups-service")
            .contains(expectedWorkload)
        || !"true".equals(environment.get("FIREMUD_SMOKE_FIXED_DEMO_OBSERVER_ENABLED"))
        || !"dev".equals(environment.get("FIREMUD_GRPC_WORKLOAD_NAMESPACE"))) {
      throw unavailable();
    }
    byte[] raw =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            observerFile("installation.json"),
            MAX_BINDING_BYTES,
            FixedDemoCatalogObserver::unavailable);
    if (!digest(raw).equals(environment.get("FIREMUD_SMOKE_FIXED_DEMO_OBSERVER_BINDING_SHA256"))) {
      throw unavailable();
    }
    JsonNode root = JSON.readTree(raw);
    if (!root.isObject()
        || !BINDING_FIELDS.equals(root.propertyNames())
        || !"firemud-fixed-demo-catalog-observer/v1".equals(text(root, "schema"))
        || !expectedWorkload.equals(text(root, "workload"))
        || !"dev".equals(text(root, "namespace"))) {
      throw unavailable();
    }
    String runId = text(root, "runId");
    String requestId = text(root, "catalogRequestId");
    UUID request = UUID.fromString(requestId);
    if (!runId.equals(environment.get("FIREMUD_SMOKE_RUN_ID"))
        || !runId.matches("[a-z0-9][a-z0-9-]{0,127}")
        || !requestId.equals(request.toString())
        || request.equals(new UUID(0, 0))) {
      throw unavailable();
    }
    JsonNode relations = root.get("relationIds");
    if (!relations.isObject() || relations.isEmpty() || relations.size() > 64) {
      throw unavailable();
    }
    Map<String, Long> relationIds = new HashMap<>();
    for (String name : relations.propertyNames()) {
      relationIds.put(identifier(name), oid(relations, name));
    }
    return new Installation(
        expectedWorkload,
        "dev",
        runId,
        request,
        identifier(text(root, "database")),
        oid(root, "databaseId"),
        identifier(text(root, "sqlSchema")),
        oid(root, "schemaId"),
        oid(root, "schemaOwnerId"),
        identifier(text(root, "login")),
        oid(root, "loginId"),
        Map.copyOf(relationIds));
  }

  private static Path certificate(String variable) {
    String configured = System.getenv(variable);
    if (configured == null) throw unavailable();
    Path path = Path.of(configured);
    if (!path.isAbsolute()
        || !path.equals(path.normalize())
        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      throw unavailable();
    }
    return path;
  }

  @SuppressFBWarnings(
      value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
      justification = "The isolated installer mounts both observer inputs at a fixed private path.")
  private static Path observerFile(String name) {
    return Path.of(ROOT, name);
  }

  private static String text(JsonNode root, String field) {
    var value = root.get(field);
    if (value == null || !value.isTextual()) throw unavailable();
    return value.asString();
  }

  private static String identifier(String value) {
    if (!value.matches("[a-z][a-z0-9_]{0,62}")) throw unavailable();
    return value;
  }

  private static long oid(JsonNode root, String field) {
    var value = root.get(field);
    if (value == null
        || !value.isIntegralNumber()
        || !value.canConvertToLong()
        || value.longValue() < 1
        || value.longValue() > 0xffffffffL) {
      throw unavailable();
    }
    return value.longValue();
  }

  private static String digest(byte[] source) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Fixed Demo catalog observer installation is unavailable");
  }

  public record Installation(
      String workload,
      String namespace,
      String runId,
      UUID catalogRequestId,
      String database,
      long databaseId,
      String schema,
      long schemaId,
      long schemaOwnerId,
      String login,
      long loginId,
      Map<String, Long> relationIds) {
    public Installation {
      relationIds = Map.copyOf(relationIds);
    }

    public String jdbcUrl() {
      return "jdbc:postgresql://postgres.dev.svc.cluster.local:5432/"
          + database
          + "?connectTimeout=3&socketTimeout=10";
    }

    public String readPassword() {
      byte[] bytes =
          RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
              observerFile("password"), 128, FixedDemoCatalogObserver::unavailable);
      try {
        String password = new String(bytes, StandardCharsets.US_ASCII);
        if (!password.matches("[a-zA-Z0-9_-]{32,128}")) throw unavailable();
        return password;
      } finally {
        java.util.Arrays.fill(bytes, (byte) 0);
      }
    }
  }

  private static final class WorkloadOnly implements ServerInterceptor {
    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      if (headers.containsKey(AUTHORIZATION)) {
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return next.startCall(call, headers);
    }
  }
}
