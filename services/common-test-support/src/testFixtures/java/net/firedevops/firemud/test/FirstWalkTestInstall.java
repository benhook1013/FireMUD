package net.firedevops.firemud.test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;

/**
 * Writes one controlled first-walk mount for startup tests: a workload identity, an operator CA and
 * an authored target. It is test input only, never an installation.
 */
public final class FirstWalkTestInstall {
  public static final String CLUSTER_UID = "11111111-1111-4111-8111-111111111111";
  public static final String NAMESPACE_UID = "22222222-2222-4222-8222-222222222222";
  private final Path root;
  private final LoopbackMtlsTestPki.Pki pki;
  private final LoopbackMtlsTestPki.Pki operator;
  private final Map<String, String> properties = new TreeMap<>();

  private FirstWalkTestInstall(
      Path root, LoopbackMtlsTestPki.Pki pki, LoopbackMtlsTestPki.Pki operator) {
    this.root = root;
    this.pki = pki;
    this.operator = operator;
  }

  /** {@code callers} also get client certificates from the same workload CA. */
  public static FirstWalkTestInstall create(Path directory, String service, String... callers)
      throws Exception {
    var identities = new ArrayList<LoopbackMtlsTestPki.IdentitySpec>();
    identities.add(new LoopbackMtlsTestPki.IdentitySpec("server", uri(service), true));
    for (var caller : callers) {
      identities.add(new LoopbackMtlsTestPki.IdentitySpec(caller, uri(caller), false));
    }
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "first-walk-workload-ca", identities.toArray(LoopbackMtlsTestPki.IdentitySpec[]::new));
    return create(directory, pki, "server");
  }

  /** One service of an installation whose workloads share one CA; the alias names its identity. */
  public static FirstWalkTestInstall create(
      Path directory, LoopbackMtlsTestPki.Pki pki, String alias) throws Exception {
    var workload =
        pki.clientProperties(
            Files.createDirectories(directory.resolve("workload")), pki.identity(alias));
    var operator =
        LoopbackMtlsTestPki.createInProcess(
            "FireMUD playable-dev installation operator CA",
            new LoopbackMtlsTestPki.IdentitySpec(
                "operator", uri("playable-dev-installation-operator"), false));
    var install =
        new FirstWalkTestInstall(
            Files.createDirectories(directory.resolve("mount")), pki, operator);
    install.write("operator/ca.crt", pem(operator.caCertificate()));
    install.write("pod/uid", "33333333-3333-4333-8333-333333333333");
    install.set("firemud.first-walk.enabled", "true");
    install.set("firemud.first-walk.mount-root", install.root.toString());
    install.set("firemud.first-walk.pod-ip", "127.0.0.1");
    install.set("firemud.first-walk.cluster-uid", CLUSTER_UID);
    install.set("firemud.first-walk.namespace-uid", NAMESPACE_UID);
    install.set("firemud.first-walk.generation", "test-1");
    install.set("firemud.grpc.workload-namespace", "playable-dev");
    install.set("firemud.grpc.cert-chain", workload.getCertChain());
    install.set("firemud.grpc.private-key", workload.getPrivateKey());
    install.set("firemud.grpc.ca-cert", workload.getCaCert());
    install.target(
        "{\"schema\":\"firemud-first-walk-authored-target/v2\",\"namespace\":\"playable-dev\","
            + "\"clusterUid\":\""
            + CLUSTER_UID
            + "\",\"namespaceUid\":\""
            + NAMESPACE_UID
            + "\",\"generation\":\"test-1\","
            + "\"tenantId\":\"44444444-4444-4444-8444-444444444444\","
            + "\"versionId\":\"55555555-5555-4555-8555-555555555555\","
            + "\"gameDesignVersionRowId\":7,\"tenantSlug\":\"small-tenant\","
            + "\"worldSlug\":\"small-world\",\"realmSlug\":\"small-realm\","
            + "\"sourceOperationId\":\"66666666-6666-4666-8666-666666666666\","
            + "\"sourceEvidenceDigest\":\"sha256:"
            + "a".repeat(64)
            + "\",\"initialReceiptDigest\":\"sha256:"
            + "b".repeat(64)
            + "\"}");
    return install;
  }

  public FirstWalkTestInstall set(String name, String value) {
    properties.put(name, value);
    return this;
  }

  /** Writes the authored target and pins its exact digest. */
  public FirstWalkTestInstall target(String json) throws Exception {
    write("target/target.json", json);
    return set(
        "firemud.first-walk.target-sha256",
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(StandardCharsets.UTF_8))));
  }

  public Path write(String relative, String content) throws Exception {
    var file = root.resolve(relative);
    Files.createDirectories(Objects.requireNonNull(file.getParent()));
    return Files.writeString(file, content);
  }

  public Path root() {
    return root;
  }

  public String[] properties() {
    return properties.entrySet().stream()
        .map(entry -> entry.getKey() + "=" + entry.getValue())
        .toArray(String[]::new);
  }

  /** Offers every setting to a whole-application test, with the ordinary server's TLS files. */
  public void register(BiConsumer<String, Supplier<Object>> registry) {
    properties.forEach((name, value) -> registry.accept(name, () -> value));
    registry.accept("firemud.grpc.plaintext", () -> "false");
    registry.accept("FIREMUD_GRPC_CERT_CHAIN_PATH", () -> tls().getCertChain());
    registry.accept("FIREMUD_GRPC_PRIVATE_KEY_PATH", () -> tls().getPrivateKey());
    registry.accept("FIREMUD_GRPC_CA_CERT_PATH", () -> tls().getCaCert());
  }

  /** The service's own outbound TLS files, as Spring would bind them. */
  public CommonGrpcClientProperties tls() {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain(properties.get("firemud.grpc.cert-chain"));
    tls.setPrivateKey(properties.get("firemud.grpc.private-key"));
    tls.setCaCert(properties.get("firemud.grpc.ca-cert"));
    return tls;
  }

  /** Client TLS files for one of the callers named at creation. */
  public CommonGrpcClientProperties caller(Path directory, String caller) throws Exception {
    return pki.clientProperties(Files.createDirectories(directory), pki.identity(caller));
  }

  /** The installation operator's own client TLS files for this service's loopback listeners. */
  public CommonGrpcClientProperties operator(Path directory) throws Exception {
    var tls =
        operator.clientProperties(
            Files.createDirectories(directory), operator.identity("operator"));
    tls.setCaCert(properties.get("firemud.grpc.ca-cert"));
    return tls;
  }

  /** Changes that must each stop a service from starting, by name. */
  public static Map<String, List<String>> refusals() {
    var changes = new TreeMap<String, List<String>>();
    changes.put("another namespace", List.of("firemud.grpc.workload-namespace=firemud"));
    changes.put("no pod address", List.of("firemud.first-walk.pod-ip="));
    changes.put("a public pod address", List.of("firemud.first-walk.pod-ip=8.8.8.8"));
    changes.put("no certificate", List.of("firemud.grpc.cert-chain=/missing/tls.crt"));
    changes.put(
        "the fixture as well", List.of("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true"));
    changes.put(
        "a run-owned profile", List.of("spring.profiles.active=run-owned-kind-runtime-catalog"));
    changes.put("a test data seeder", List.of("firemud.smoke.seed-demo-runtime.enabled=true"));
    return changes;
  }

  private static String uri(String service) {
    return "spiffe://firemud/ns/playable-dev/sa/" + service;
  }

  private static String pem(X509Certificate certificate) throws Exception {
    return pem("CERTIFICATE", certificate.getEncoded());
  }

  private static String pem(String type, byte[] der) {
    return "-----BEGIN "
        + type
        + "-----\n"
        + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
        + "\n-----END "
        + type
        + "-----\n";
  }
}
