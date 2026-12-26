package net.firedevops.firemud.test;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/** Test-only PKI for loopback mTLS proofs. */
public final class LoopbackMtlsTestPki {
  private static final String STORE_PASSWORD = "test-only-store-password";
  private static final SecureRandom RANDOM = new SecureRandom();

  private LoopbackMtlsTestPki() {}

  public static Pki create(Path directory, String caCommonName, IdentitySpec... identities)
      throws Exception {
    return create(directory, caCommonName, false, identities);
  }

  /** Reads each freshly signed test leaf directly from its certificate output. */
  public static Pki createWithDirectSignedLeafRead(
      Path directory, String caCommonName, IdentitySpec... identities) throws Exception {
    return create(directory, caCommonName, true, identities);
  }

  /** Issues a fresh CA and role-specific leaves entirely in memory. */
  public static Pki createInProcess(String caCommonName, IdentitySpec... identities)
      throws Exception {
    return createInProcessForServerAuthority(caCommonName, "localhost", identities);
  }

  /** Issues in-memory test leaves with the server's exact DNS authority. */
  public static Pki createInProcessForServerAuthority(
      String caCommonName, String serverAuthority, IdentitySpec... identities) throws Exception {
    // A host clock correction between fixture issuance and the handshake can move time back.
    return createInProcess(
        caCommonName, serverAuthority, Duration.ofMinutes(-1), Duration.ofDays(30), identities);
  }

  /** Issues test leaves with an explicit validity interval relative to issuance time. */
  public static Pki createInProcessWithLeafValidity(
      String caCommonName,
      Duration leafStartOffset,
      Duration leafEndOffset,
      IdentitySpec... identities)
      throws Exception {
    return createInProcess(caCommonName, "localhost", leafStartOffset, leafEndOffset, identities);
  }

  /**
   * Issues one leaf per service as an installation does: valid as client and as server, with the
   * service's workload URI and its name inside the cluster. Each alias is the service's name;
   * {@code service#label} names another leaf of that service, such as its renewal, and {@code
   * service#server-only} one that no client may use and {@code service#localhost-only} one without
   * its name inside the cluster.
   */
  public static Pki createWorkloadsInProcess(
      String caCommonName, String namespace, String... services) throws Exception {
    return createInProcess(
        caCommonName,
        Duration.ofMinutes(-1),
        Duration.ofDays(30),
        Arrays.stream(services)
            .map(alias -> {
              String service = alias.split("#", 2)[0];
              return new Leaf(
                  alias,
                  "spiffe://firemud/ns/" + namespace + "/sa/" + service,
                  alias.endsWith("#localhost-only")
                      ? List.of("localhost")
                      : List.of(service + "." + namespace + ".svc.cluster.local", "localhost"),
                  alias.endsWith("#server-only")
                      ? new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth}
                      : new KeyPurposeId[] {
                        KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth
                      });
            })
            .toList());
  }

  private record Leaf(
      String alias, String workloadUri, List<String> dnsNames, KeyPurposeId... purposes) {}

  private static Pki createInProcess(
      String caCommonName,
      String serverAuthority,
      Duration leafStartOffset,
      Duration leafEndOffset,
      IdentitySpec... identities)
      throws Exception {
    if (serverAuthority == null || serverAuthority.isBlank()) {
      throw new IllegalArgumentException("test server authority is required");
    }
    return createInProcess(
        caCommonName,
        leafStartOffset,
        leafEndOffset,
        Arrays.stream(identities)
            .map(spec ->
                new Leaf(
                    spec.alias(),
                    spec.workloadUri(),
                    List.of(spec.server() ? serverAuthority : "localhost"),
                    spec.server() ? KeyPurposeId.id_kp_serverAuth : KeyPurposeId.id_kp_clientAuth))
            .toList());
  }

  private static Pki createInProcess(
      String caCommonName, Duration leafStartOffset, Duration leafEndOffset, List<Leaf> identities)
      throws Exception {
    var keys = KeyPairGenerator.getInstance("RSA");
    keys.initialize(2048);
    var caKey = keys.generateKeyPair();
    var caName = new X500Name("CN=" + caCommonName);
    var now = Instant.now();
    var leafValidFrom = now.plus(leafStartOffset);
    var leafValidTo = now.plus(leafEndOffset);
    var validFrom = Date.from(leafValidFrom.isBefore(now) ? leafValidFrom : now.minusSeconds(60));
    var validTo = Date.from(leafValidTo.isAfter(now) ? leafValidTo : now.plus(Duration.ofDays(30)));
    var extensions = new JcaX509ExtensionUtils();
    var converter = new JcaX509CertificateConverter();
    var signer = new JcaContentSignerBuilder("SHA384withRSA");
    var root =
        new JcaX509v3CertificateBuilder(
            caName,
            new BigInteger(128, RANDOM).setBit(127),
            validFrom,
            validTo,
            caName,
            caKey.getPublic());
    root.addExtension(Extension.basicConstraints, false, new BasicConstraints(0));
    root.addExtension(
        Extension.keyUsage, false, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
    root.addExtension(
        Extension.subjectKeyIdentifier,
        false,
        extensions.createSubjectKeyIdentifier(caKey.getPublic()));
    var ca = converter.getCertificate(root.build(signer.build(caKey.getPrivate())));

    var issued = new LinkedHashMap<String, Identity>();
    for (var spec : identities) {
      var key = keys.generateKeyPair();
      var leaf =
          new JcaX509v3CertificateBuilder(
              ca,
              new BigInteger(128, RANDOM).setBit(127),
              Date.from(leafValidFrom),
              Date.from(leafValidTo),
              new X500Name("CN=" + spec.alias()),
              key.getPublic());
      leaf.addExtension(Extension.basicConstraints, false, new BasicConstraints(false));
      leaf.addExtension(
          Extension.keyUsage,
          false,
          new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
      leaf.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(spec.purposes()));
      var subjectAltNames = new ArrayList<GeneralName>();
      if (spec.workloadUri() != null) {
        subjectAltNames.add(
            new GeneralName(GeneralName.uniformResourceIdentifier, spec.workloadUri()));
      }
      for (var name : spec.dnsNames()) {
        subjectAltNames.add(new GeneralName(GeneralName.dNSName, name));
      }
      subjectAltNames.add(new GeneralName(GeneralName.iPAddress, "127.0.0.1"));
      leaf.addExtension(
          Extension.subjectAlternativeName,
          false,
          new GeneralNames(subjectAltNames.toArray(GeneralName[]::new)));
      leaf.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          extensions.createSubjectKeyIdentifier(key.getPublic()));
      leaf.addExtension(
          Extension.authorityKeyIdentifier,
          false,
          extensions.createAuthorityKeyIdentifier(caKey.getPublic()));
      var certificate = converter.getCertificate(leaf.build(signer.build(caKey.getPrivate())));
      certificate.verify(ca.getPublicKey());
      if (issued.putIfAbsent(spec.alias(), new Identity(key.getPrivate(), certificate)) != null) {
        throw new IllegalArgumentException("duplicate test certificate alias: " + spec.alias());
      }
    }
    return new Pki(ca, issued);
  }

  public enum ServerLeafKeyUsage {
    ABSENT,
    SIGNATURE_ONLY,
    CERT_SIGN_ONLY,
    SIGNATURE_AND_ENCIPHERMENT
  }

  /** Writes a fresh server leaf, intermediate and self-signed root with independent test dates. */
  public static CommonGrpcClientProperties serverChainProperties(
      Path directory,
      Duration intermediateStartOffset,
      Duration intermediateEndOffset,
      Duration rootEndOffset)
      throws Exception {
    return serverChainProperties(
        directory,
        intermediateStartOffset,
        intermediateEndOffset,
        rootEndOffset,
        ServerLeafKeyUsage.SIGNATURE_AND_ENCIPHERMENT,
        false);
  }

  /** Varies only leaf usage and the exported private key in a synthetic chain. */
  public static CommonGrpcClientProperties serverChainProperties(
      Path directory,
      Duration intermediateStartOffset,
      Duration intermediateEndOffset,
      Duration rootEndOffset,
      ServerLeafKeyUsage usage,
      boolean issuerPrivateKey)
      throws Exception {
    var keys = KeyPairGenerator.getInstance("RSA");
    keys.initialize(2048);
    var rootKey = keys.generateKeyPair();
    var intermediateKey = keys.generateKeyPair();
    var leafKey = keys.generateKeyPair();
    var rootName = new X500Name("CN=fixture-chain-root");
    var intermediateName = new X500Name("CN=fixture-chain-intermediate");
    var leafName = new X500Name("CN=fixture-chain-leaf");
    var now = Instant.now();
    var root =
        issueChainCertificate(
            rootName,
            rootName,
            rootKey,
            rootKey.getPrivate(),
            now.minus(Duration.ofDays(4)),
            now.plus(rootEndOffset),
            true,
            usage);
    var intermediate =
        issueChainCertificate(
            rootName,
            intermediateName,
            intermediateKey,
            rootKey.getPrivate(),
            now.plus(intermediateStartOffset),
            now.plus(intermediateEndOffset),
            true,
            usage);
    var leaf =
        issueChainCertificate(
            intermediateName,
            leafName,
            leafKey,
            intermediateKey.getPrivate(),
            now.minus(Duration.ofDays(1)),
            now.plus(Duration.ofDays(1)),
            false,
            usage);
    root.verify(rootKey.getPublic());
    intermediate.verify(rootKey.getPublic());
    leaf.verify(intermediateKey.getPublic());

    StringBuilder chain = new StringBuilder();
    for (var certificate : List.of(leaf, intermediate, root)) {
      chain
          .append("-----BEGIN CERTIFICATE-----\n")
          .append(
              Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(certificate.getEncoded()))
          .append("\n-----END CERTIFICATE-----\n");
    }
    var properties = new CommonGrpcClientProperties();
    properties.setPlaintext(false);
    properties.setCertChain(
        Files.writeString(directory.resolve("chain.crt"), chain, StandardCharsets.US_ASCII)
            .toString());
    properties.setPrivateKey(
        writePem(
                directory.resolve("chain.key"),
                "PRIVATE KEY",
                (issuerPrivateKey ? intermediateKey : leafKey).getPrivate().getEncoded())
            .toString());
    return properties;
  }

  private static X509Certificate issueChainCertificate(
      X500Name issuer,
      X500Name subject,
      KeyPair subjectKey,
      PrivateKey signerKey,
      Instant from,
      Instant to,
      boolean ca,
      ServerLeafKeyUsage usage)
      throws Exception {
    var builder =
        new JcaX509v3CertificateBuilder(
            issuer,
            new BigInteger(128, RANDOM).setBit(127),
            Date.from(from),
            Date.from(to),
            subject,
            subjectKey.getPublic());
    builder.addExtension(Extension.basicConstraints, false, new BasicConstraints(ca));
    if (ca || usage != ServerLeafKeyUsage.ABSENT) {
      int bits =
          ca
              ? KeyUsage.keyCertSign | KeyUsage.cRLSign
              : switch (usage) {
                case SIGNATURE_ONLY -> KeyUsage.digitalSignature;
                case CERT_SIGN_ONLY -> KeyUsage.keyCertSign;
                case SIGNATURE_AND_ENCIPHERMENT ->
                    KeyUsage.digitalSignature | KeyUsage.keyEncipherment;
                case ABSENT -> throw new IllegalArgumentException("Missing test leaf key usage");
              };
      builder.addExtension(Extension.keyUsage, false, new KeyUsage(bits));
    }
    if (!ca) {
      builder.addExtension(
          Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
    }
    return new JcaX509CertificateConverter()
        .getCertificate(
            builder.build(new JcaContentSignerBuilder("SHA384withRSA").build(signerKey)));
  }

  private static Pki create(
      Path directory,
      String caCommonName,
      boolean readSignedLeafDirectly,
      IdentitySpec... identities)
      throws Exception {
    Path caStore = directory.resolve("test-ca.p12");
    keytool(
        "-genkeypair",
        "-alias",
        "test-ca",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-dname",
        "CN=" + caCommonName,
        "-validity",
        "30",
        "-ext",
        "BC=ca:true",
        "-ext",
        "KU=keyCertSign,cRLSign",
        "-storetype",
        "PKCS12",
        "-keystore",
        caStore.toString(),
        "-storepass",
        STORE_PASSWORD,
        "-keypass",
        STORE_PASSWORD);
    Path caFile = directory.resolve("test-ca.crt");
    keytool(
        "-exportcert",
        "-alias",
        "test-ca",
        "-keystore",
        caStore.toString(),
        "-storetype",
        "PKCS12",
        "-storepass",
        STORE_PASSWORD,
        "-file",
        caFile.toString(),
        "-rfc");
    X509Certificate caCertificate = readCertificate(caFile);
    var issued = new java.util.LinkedHashMap<String, Identity>();
    for (IdentitySpec identity : identities) {
      Identity material =
          issueIdentity(
              directory, caStore, caFile, caCertificate, identity, readSignedLeafDirectly);
      if (issued.putIfAbsent(identity.alias(), material) != null) {
        throw new IllegalArgumentException("duplicate test certificate alias: " + identity.alias());
      }
    }
    return new Pki(caCertificate, Map.copyOf(issued));
  }

  public static CommonGrpcClientProperties placeholderTls(Path directory) throws IOException {
    var tls = new CommonGrpcClientProperties();
    tls.setPlaintext(false);
    tls.setCertChain(
        Files.writeString(directory.resolve("client.crt"), "synthetic cert").toString());
    tls.setPrivateKey(
        Files.writeString(directory.resolve("client.key"), "synthetic key").toString());
    tls.setCaCert(Files.writeString(directory.resolve("ca.crt"), "synthetic CA").toString());
    return tls;
  }

  /** A null URI deliberately issues only DNS/IP SANs, for missing-workload-identity proofs. */
  public record IdentitySpec(String alias, String workloadUri, boolean server) {
    public static IdentitySpec withoutWorkloadUri(String alias, boolean server) {
      return new IdentitySpec(alias, null, server);
    }
  }

  public record Identity(PrivateKey privateKey, X509Certificate certificate) {}

  public record Pki(X509Certificate caCertificate, Map<String, Identity> identities) {
    public Pki {
      identities = Map.copyOf(identities);
    }

    public Identity identity(String alias) {
      Identity identity = identities.get(alias);
      if (identity == null) {
        throw new IllegalArgumentException("unknown test certificate alias: " + alias);
      }
      return identity;
    }

    /** Creates fresh server key managers using the existing issued identity and CA chain. */
    public KeyManagerFactory keyManagerFactory(Identity identity)
        throws GeneralSecurityException, IOException {
      char[] password = STORE_PASSWORD.toCharArray();
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(null, password);
      store.setKeyEntry(
          "identity",
          identity.privateKey(),
          password,
          new X509Certificate[] {identity.certificate(), caCertificate});
      KeyManagerFactory factory =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      factory.init(store, password);
      return factory;
    }

    /** Creates fresh trust managers containing only this fixture's CA. */
    public TrustManagerFactory trustManagerFactory() throws GeneralSecurityException, IOException {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(null, null);
      store.setCertificateEntry("test-ca", caCertificate);
      TrustManagerFactory factory =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      factory.init(store);
      return factory;
    }

    public CommonGrpcClientProperties clientProperties(Path directory, Identity identity)
        throws IOException, CertificateEncodingException {
      Path clientDirectory = Files.createTempDirectory(directory, "loopback-mtls-client-");
      Path certificate =
          writePem(
              clientDirectory.resolve("client.crt"),
              "CERTIFICATE",
              identity.certificate().getEncoded());
      Path privateKey =
          writePem(
              clientDirectory.resolve("client.key"),
              "PRIVATE KEY",
              identity.privateKey().getEncoded());
      Path caFile =
          writePem(
              clientDirectory.resolve("client-ca.crt"), "CERTIFICATE", caCertificate.getEncoded());
      var properties = new CommonGrpcClientProperties();
      properties.setPlaintext(false);
      properties.setCertChain(certificate.toString());
      properties.setPrivateKey(privateKey.toString());
      properties.setCaCert(caFile.toString());
      return properties;
    }
  }

  private static Identity issueIdentity(
      Path directory,
      Path caStore,
      Path caFile,
      X509Certificate caCertificate,
      IdentitySpec identity,
      boolean readSignedLeafDirectly)
      throws Exception {
    String alias = identity.alias();
    String san =
        (identity.workloadUri() == null ? "" : "URI:" + identity.workloadUri() + ",")
            + "DNS:localhost,IP:127.0.0.1";
    Path store = directory.resolve(alias + ".p12");
    Path request = directory.resolve(alias + ".csr");
    Path certificate = directory.resolve(alias + ".crt");
    keytool(
        "-genkeypair",
        "-alias",
        alias,
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-dname",
        "CN=" + alias,
        "-validity",
        "30",
        "-ext",
        "KU=digitalSignature,keyEncipherment",
        "-ext",
        "EKU=" + (identity.server() ? "serverAuth" : "clientAuth"),
        "-ext",
        "SAN=" + san,
        "-storetype",
        "PKCS12",
        "-keystore",
        store.toString(),
        "-storepass",
        STORE_PASSWORD,
        "-keypass",
        STORE_PASSWORD);
    keytool(
        "-certreq",
        "-alias",
        alias,
        "-keystore",
        store.toString(),
        "-storetype",
        "PKCS12",
        "-storepass",
        STORE_PASSWORD,
        "-file",
        request.toString(),
        "-ext",
        "SAN=" + san);
    keytool(
        "-gencert",
        "-alias",
        "test-ca",
        "-keystore",
        caStore.toString(),
        "-storetype",
        "PKCS12",
        "-storepass",
        STORE_PASSWORD,
        "-infile",
        request.toString(),
        "-outfile",
        certificate.toString(),
        "-validity",
        "30",
        "-rfc",
        "-ext",
        "BC=ca:false",
        "-ext",
        "KU=digitalSignature,keyEncipherment",
        "-ext",
        "EKU=" + (identity.server() ? "serverAuth" : "clientAuth"),
        "-ext",
        "SAN=" + san);
    if (!readSignedLeafDirectly) {
      keytool(
          "-importcert",
          "-alias",
          "test-ca",
          "-keystore",
          store.toString(),
          "-storetype",
          "PKCS12",
          "-storepass",
          STORE_PASSWORD,
          "-file",
          caFile.toString(),
          "-noprompt");
      keytool(
          "-importcert",
          "-alias",
          alias,
          "-keystore",
          store.toString(),
          "-storetype",
          "PKCS12",
          "-storepass",
          STORE_PASSWORD,
          "-file",
          certificate.toString(),
          "-noprompt");
    }
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(store)) {
      keyStore.load(input, STORE_PASSWORD.toCharArray());
    }
    PrivateKey privateKey = (PrivateKey) keyStore.getKey(alias, STORE_PASSWORD.toCharArray());
    X509Certificate storedCertificate = (X509Certificate) keyStore.getCertificate(alias);
    if (!readSignedLeafDirectly) {
      return new Identity(privateKey, storedCertificate);
    }

    X509Certificate signedLeaf = readCertificate(certificate);
    if (privateKey == null
        || storedCertificate == null
        || !signedLeaf.getPublicKey().equals(storedCertificate.getPublicKey())) {
      throw new GeneralSecurityException(
          "Signed test leaf does not match generated keypair: " + alias);
    }
    signedLeaf.verify(caCertificate.getPublicKey());
    return new Identity(privateKey, signedLeaf);
  }

  private static void keytool(String... arguments) throws Exception {
    Path executable =
        Path.of(
            System.getProperty("java.home"),
            "bin",
            System.getProperty("os.name").toLowerCase().contains("windows")
                ? "keytool.exe"
                : "keytool");
    var command = new ArrayList<String>();
    command.add(executable.toString());
    command.addAll(List.of(arguments));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      process.waitFor(5, TimeUnit.SECONDS);
      throw new IllegalStateException("keytool timed out");
    }
    String output;
    try (var stream = process.getInputStream()) {
      output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    if (process.exitValue() != 0) {
      throw new IllegalStateException("keytool failed: " + output);
    }
  }

  private static X509Certificate readCertificate(Path path) throws Exception {
    try (var input = Files.newInputStream(path)) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
    }
  }

  private static Path writePem(Path path, String label, byte[] bytes) throws IOException {
    String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(bytes);
    return Files.writeString(
        path,
        "-----BEGIN " + label + "-----\n" + body + "\n-----END " + label + "-----\n",
        StandardCharsets.US_ASCII);
  }
}
