package net.firedevops.firemud.common.firstwalk;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import org.springframework.core.env.Environment;

/**
 * One service's validated first-walk settings: its own mounted workload identity, its Pod address
 * and the mount root. Creating it refuses anything but an ordinary playable-dev installation.
 */
public final class FirstWalkWorkload {
  public static final String NAMESPACE = DevOperatorAction.NAMESPACE;
  public static final String PREFIX = "firemud.first-walk";
  public static final String ENABLED = PREFIX + ".enabled";

  /** The type of a DNS name among a certificate's subject alternative names. */
  private static final Integer DNS_NAME = 2;

  private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";
  private static final String ANY_USAGE = "2.5.29.37.0";
  private static final String FIXTURE = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED";
  private static final int MAX_CERTIFICATE_BYTES = 64 * 1024;
  private final Environment environment;
  private final String service;
  private final String podIp;
  private final Path root;
  private final CommonGrpcClientProperties tls;
  private final KeyManagerFactory keys;
  private final TrustManagerFactory trust;
  private final X509Certificate workloadCa;
  private final LoggingInterceptor logging;
  private final MetricsInterceptor metrics;
  private final TracingInterceptor tracing;

  private FirstWalkWorkload(
      Environment environment,
      String service,
      CommonGrpcClientProperties clientTls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    this.environment = environment;
    this.service = service;
    this.logging = Objects.requireNonNull(logging, "logging");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.tracing = Objects.requireNonNull(tracing, "tracing");
    podIp = setting("pod-ip");
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(true, NAMESPACE, podIp + ":1");
    root = Path.of(environment.getProperty(PREFIX + ".mount-root", "/run/firemud/first-walk"));
    if (!root.isAbsolute()) throw refused("mount-root must be absolute");
    tls = FileBackedMtls.require(clientTls, "First-walk " + service).copy();
    try {
      workloadCa = single(Files.readAllBytes(Path.of(tls.getCaCert())));
      requireCa(workloadCa);
      keys =
          new FirstWalkWorkloadKeys(
                  Path.of(tls.getCertChain()), Path.of(tls.getPrivateKey()), this::requireOwnLeaf)
              .factory();
      trust = trustOnly("first-walk-workload", workloadCa);
    } catch (IOException | GeneralSecurityException | RuntimeException invalid) {
      // The cause can quote key material, so only the reason is kept.
      throw refused("the mounted workload certificate, key and CA do not match this service");
    }
  }

  /** Accept only the boolean literals understood by the first-walk configuration gate. */
  public static boolean enabled(String value) {
    return switch (value) {
      case "true" -> true;
      case "false" -> false;
      default -> throw refused(ENABLED + " must be true or false");
    };
  }

  /** Validates everything common to every service; the caller asks for its own files afterwards. */
  public static FirstWalkWorkload require(
      Environment environment,
      String service,
      CommonGrpcClientProperties clientTls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    if (!enabled(environment.getProperty(ENABLED, "false"))) throw refused("it is not enabled");
    if (!NAMESPACE.equals(environment.getProperty("firemud.grpc.workload-namespace"))) {
      throw refused("the workload namespace is not " + NAMESPACE);
    }
    if (environment.getProperty(FIXTURE, Boolean.class, false)
        || Arrays.stream(environment.getActiveProfiles())
            .anyMatch(profile ->
                profile.contains("run-owned-kind") || profile.contains("installed-play-kind"))) {
      throw refused("the run-owned fixture is also enabled");
    }
    for (var seeder : List.of("seed-demo-account", "seed-demo-runtime")) {
      if (environment.getProperty("firemud.smoke." + seeder + ".enabled", Boolean.class, false)) {
        throw refused("the test data seeder " + seeder + " is also enabled");
      }
    }
    return new FirstWalkWorkload(environment, service, clientTls, logging, metrics, tracing);
  }

  /** This Pod's own private listener address for one of {@link FirstWalkPorts}. */
  public String address(int port) {
    return podIp + ":" + port;
  }

  /** Install-tool listeners stay inside the Pod and are reached by port-forward. */
  public static String operatorAddress(int port) {
    return "127.0.0.1:" + port;
  }

  /** Another owner's private listener, by the DNS name in its certificate. */
  public static String endpoint(String service, int port) {
    return host(service) + ":" + port;
  }

  private static String host(String service) {
    return service + "." + NAMESPACE + ".svc.cluster.local";
  }

  /**
   * For clients that outlive a certificate: every channel built with these settings, by any
   * factory, uses the pair mounted at each new connection.
   */
  public CommonGrpcClientProperties tls() {
    return tls.presenting(keys);
  }

  public GrpcChannelFactory channels() {
    return new GrpcChannelFactory();
  }

  /** The mounted pair, which follows renewals. */
  public KeyManagerFactory keys() {
    return keys;
  }

  public TrustManagerFactory trust() {
    return trust;
  }

  public LoggingInterceptor logging() {
    return logging;
  }

  public MetricsInterceptor metrics() {
    return metrics;
  }

  public TracingInterceptor tracing() {
    return tracing;
  }

  /** The CA that issued this workload's own certificate. */
  public X509Certificate workloadCa() {
    return workloadCa;
  }

  /** The install tool's own CA, which must not be the workload CA. */
  public X509Certificate operatorCa() {
    try {
      var ca = single(FirstWalkFiles.read(root, "operator", "ca.crt", MAX_CERTIFICATE_BYTES));
      requireCa(ca);
      if (ca.getPublicKey().equals(workloadCa.getPublicKey())) {
        throw refused("the operator CA is the workload CA");
      }
      return ca;
    } catch (GeneralSecurityException invalid) {
      throw refused("operator/ca.crt is not one valid CA certificate");
    }
  }

  /** Trust in only {@link #operatorCa}. */
  public TrustManagerFactory operatorTrust() {
    var ca = operatorCa();
    try {
      return trustOnly("first-walk-operator", ca);
    } catch (IOException | GeneralSecurityException invalid) {
      throw refused("operator/ca.crt cannot be trusted");
    }
  }

  private static TrustManagerFactory trustOnly(String alias, X509Certificate ca)
      throws IOException, GeneralSecurityException {
    var store = KeyStore.getInstance(KeyStore.getDefaultType());
    store.load(null, null);
    store.setCertificateEntry(alias, ca);
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(store);
    return factory;
  }

  /** The mounted authored target, checked against this installation's own scope. */
  public FirstWalkAuthoredTarget target() {
    var target =
        FirstWalkAuthoredTarget.parse(
            FirstWalkFiles.read(root, "target", "target.json", FirstWalkAuthoredTarget.MAX_BYTES),
            setting("target-sha256"));
    if (!target.clusterUid().equals(uuidSetting("cluster-uid"))
        || !target.namespaceUid().equals(uuidSetting("namespace-uid"))
        || !target.generation().equals(setting("generation"))) {
      throw refused("the authored target belongs to another installation");
    }
    return target;
  }

  /** A required {@code firemud.first-walk.*} setting. */
  public String setting(String name) {
    var value = environment.getProperty(PREFIX + "." + name);
    if (value == null || value.isBlank() || !value.equals(value.strip())) {
      throw refused(PREFIX + "." + name + " is missing");
    }
    return value;
  }

  public UUID uuidSetting(String name) {
    return uuid(setting(name), PREFIX + "." + name);
  }

  /** A mounted file of at most {@code maximumBytes}, never followed out of its directory. */
  public byte[] file(String directory, String name, int maximumBytes) {
    return FirstWalkFiles.read(root, directory, name, maximumBytes);
  }

  public Path path(String directory, String name) {
    return FirstWalkFiles.require(root, directory, name);
  }

  /** A mounted directory that is not itself a link. */
  public Path directory(String name) {
    var directory = root.resolve(name);
    if (!Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      throw refused("directory " + name + " is not mounted");
    }
    return directory;
  }

  /**
   * The password of one mounted ACL user, only when {@code username} beside it is exactly {@code
   * expectedUser}. The caller wipes it.
   */
  public char[] password(String directory, String expectedUser) {
    if (!expectedUser.equals(
        new String(file(directory, "username", 128), StandardCharsets.US_ASCII))) {
      throw refused(directory + "/username is not " + expectedUser);
    }
    byte[] raw = file(directory, "password", 4096);
    var password = new char[raw.length];
    boolean printable = raw.length > 0;
    for (int i = 0; i < raw.length; i++) {
      printable &= raw[i] > 32 && raw[i] < 127;
      password[i] = (char) raw[i];
    }
    Arrays.fill(raw, (byte) 0);
    if (!printable) {
      Arrays.fill(password, '\0');
      throw refused(directory + "/password must be printable ASCII without spaces");
    }
    return password;
  }

  /** This Pod's UID from the Downward API. */
  public UUID podUid() {
    return uuid(new String(file("pod", "uid", 36), StandardCharsets.US_ASCII), "pod/uid");
  }

  static UUID uuid(String text, String what) {
    try {
      var value = UUID.fromString(text);
      if (value.toString().equals(text) && !value.equals(new UUID(0L, 0L))) return value;
    } catch (IllegalArgumentException malformed) {
      // Reported below without the value.
    }
    throw refused(what + " is not a canonical UUID");
  }

  /** The same pair serves this workload's listeners and its outgoing channels. */
  private void requireOwnLeaf(X509Certificate leaf) throws GeneralSecurityException {
    leaf.checkValidity();
    leaf.verify(workloadCa.getPublicKey());
    if (GrpcPeerIdentity.fromCertificate(leaf)
        .filter(peer -> peer.isInNamespace(NAMESPACE) && peer.isService(service))
        .isEmpty()) {
      throw new GeneralSecurityException("Another workload's certificate");
    }
    // Other workloads reach the listeners by this name and refuse a certificate without it.
    var names = leaf.getSubjectAlternativeNames();
    if (names == null || !names.contains(List.of(DNS_NAME, host(service)))) {
      throw new GeneralSecurityException("The certificate lacks this workload's DNS name");
    }
    var usages = leaf.getExtendedKeyUsage();
    if (usages != null && !usages.contains(CLIENT_AUTH) && !usages.contains(ANY_USAGE)) {
      throw new GeneralSecurityException("The certificate cannot be used for outgoing channels");
    }
  }

  private static void requireCa(X509Certificate ca) throws GeneralSecurityException {
    ca.checkValidity();
    ca.verify(ca.getPublicKey());
    if (ca.getBasicConstraints() < 0) throw new GeneralSecurityException("Not a CA certificate");
  }

  private static X509Certificate single(byte[] pem) throws GeneralSecurityException {
    var certificates =
        CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(pem));
    if (certificates.size() != 1
        || !(certificates.iterator().next() instanceof X509Certificate certificate)) {
      throw new GeneralSecurityException("Exactly one certificate required");
    }
    return certificate;
  }

  public static IllegalStateException refused(String reason) {
    return new IllegalStateException("First walk refuses to start: " + reason);
  }
}
