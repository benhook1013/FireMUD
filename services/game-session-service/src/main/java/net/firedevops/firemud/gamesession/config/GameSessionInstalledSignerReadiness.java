package net.firedevops.firemud.gamesession.config;

import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerRepository;

final class GameSessionInstalledSignerReadiness {
  static final int PORT = 6565;
  private static final int MAX_FILE_BYTES = 16 * 1024;
  private static final String ACCOUNT_URI = "spiffe://firemud/ns/dev/sa/account-service";
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  private final GameplayAdmissionPointerRepository pointers;
  private final Path capabilityFile;
  private final String capabilityDigest;
  private final String runId;
  private final String project;
  private final String accountSpki;
  private final Path caFile;

  GameSessionInstalledSignerReadiness(
      GameplayAdmissionPointerRepository pointers,
      Path capabilityFile,
      String capabilityDigest,
      String runId,
      String project,
      String accountSpki,
      Path caFile) {
    this.pointers = pointers;
    this.capabilityFile = capabilityFile;
    this.capabilityDigest = capabilityDigest;
    this.runId = runId;
    this.project = project;
    this.accountSpki = accountSpki;
    this.caFile = caFile;
    readRunCapability();
  }

  boolean permits(ServerCall<?, ?> call, Metadata headers) {
    var transport = call.getAttributes();
    if (headers.containsKey(AUTHORIZATION)
        || !(transport.get(Grpc.TRANSPORT_ATTR_LOCAL_ADDR) instanceof InetSocketAddress local)
        || local.getPort() != PORT) {
      return false;
    }
    var session = transport.get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
    if (GrpcPeerIdentity.fromSslSession(session)
        .filter(identity -> ACCOUNT_URI.equals(identity.uri()))
        .isEmpty()) {
      return false;
    }
    try {
      var capability = readRunCapability();
      var ca = readPinnedCa(capability.caCertificateSha256());
      var accountLeaf = (X509Certificate) session.getPeerCertificates()[0];
      var localLeaf = (X509Certificate) session.getLocalCertificates()[0];
      accountLeaf.checkValidity();
      localLeaf.checkValidity();
      accountLeaf.verify(ca.getPublicKey());
      localLeaf.verify(ca.getPublicKey());
      if (!accountSpki.equals(sha256(accountLeaf.getPublicKey().getEncoded()))
          || GrpcPeerIdentity.fromCertificate(localLeaf)
              .filter(identity -> capability.gameSessionUriSan().equals(identity.uri()))
              .isEmpty()
          || GrpcPeerCertificateEvidence.fromCertificate(localLeaf)
              .filter(evidence -> capability.gameSessionLeafSha256().equals(evidence.leafSha256()))
              .isEmpty()) {
        return false;
      }
      requireClosedPointer(capability);
      return true;
    } catch (IOException | GeneralSecurityException | RuntimeException invalid) {
      return false;
    }
  }

  void requireCurrentClosedFixture() {
    var capability = readRunCapability();
    try {
      readPinnedCa(capability.caCertificateSha256());
    } catch (GeneralSecurityException | IOException invalid) {
      throw refused();
    }
    requireClosedPointer(capability);
  }

  private RunOwnedInitialAdmissionFixtureWireCodec.Capability readRunCapability() {
    if (!capabilityDigest.matches("[0-9a-f]{64}") || !accountSpki.matches("[0-9a-f]{64}")) {
      throw refused();
    }
    byte[] bytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            capabilityFile, MAX_FILE_BYTES, GameSessionInstalledSignerReadiness::refused);
    if (!capabilityDigest.equals(sha256(bytes))) {
      throw refused();
    }
    var capability = RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(bytes);
    if (!runId.equals(capability.runId()) || !project.equals(capability.composeProjectName())) {
      throw refused();
    }
    return capability;
  }

  private X509Certificate readPinnedCa(String expectedDigest)
      throws GeneralSecurityException, IOException {
    try (var input = Files.newInputStream(caFile)) {
      byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
      if (bytes.length > MAX_FILE_BYTES) {
        throw refused();
      }
      var certificates =
          CertificateFactory.getInstance("X.509")
              .generateCertificates(new ByteArrayInputStream(bytes));
      if (certificates.size() != 1
          || !(certificates.iterator().next() instanceof X509Certificate ca)
          || ca.getBasicConstraints() < 0
          || !expectedDigest.equals(sha256(ca.getEncoded()))) {
        throw refused();
      }
      ca.checkValidity();
      return ca;
    }
  }

  private void requireClosedPointer(
      RunOwnedInitialAdmissionFixtureWireCodec.Capability capability) {
    if (pointers
        .findByTenantIdAndWorldSlugAndRealmSlug(
            capability.tenantId(), capability.worldSlug(), capability.realmSlug())
        .filter(pointer -> pointer.getGameInstanceId() != null)
        .isPresent()) {
      throw refused();
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException unavailable) {
      throw refused();
    }
  }

  private static IllegalStateException refused() {
    return new IllegalStateException("Verified closed fixture required for signer readiness");
  }
}
