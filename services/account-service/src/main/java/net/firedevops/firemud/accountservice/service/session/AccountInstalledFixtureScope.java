package net.firedevops.firemud.accountservice.service.session;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding.ParsedBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding.Binding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.Capability;

/** Verifies the independently pinned owner bindings and the exact installed fixture capability. */
public final class AccountInstalledFixtureScope {
  private static final int MAX_CAPABILITY_BYTES = 16 * 1024;
  private final AccountJwtJwksApiBinding api;
  private final AccountJwtSignerMaterializerTrustBinding materializer;
  private final String namespace;
  private final String runId;
  private final String project;
  private final Path capabilityPath;
  private final byte[] capabilitySha256;

  public AccountInstalledFixtureScope(
      AccountJwtJwksApiBinding api,
      AccountJwtSignerMaterializerTrustBinding materializer,
      String namespace,
      String runId,
      String project,
      Path capabilityPath,
      String capabilitySha256) {
    this.api = Objects.requireNonNull(api);
    this.materializer = Objects.requireNonNull(materializer);
    this.namespace = Objects.requireNonNull(namespace);
    this.runId = Objects.requireNonNull(runId);
    this.project = Objects.requireNonNull(project);
    this.capabilityPath = Objects.requireNonNull(capabilityPath);
    if (!"dev".equals(namespace)
        || runId.isBlank()
        || project.isBlank()
        || !capabilityPath.isAbsolute()
        || !capabilitySha256.matches("[a-f0-9]{64}")) {
      throw new IllegalArgumentException("Installed Account fixture scope is invalid");
    }
    this.capabilitySha256 = HexFormat.of().parseHex(capabilitySha256);
  }

  public void requireCurrent() {
    requireCurrentCapability();
  }

  boolean permitsGameSessionPeer(GrpcPeerIdentity peer) {
    var certificate = GrpcPeerCertificateEvidence.current();
    if (certificate == null) {
      return false;
    }
    try {
      var capability = requireCurrentCapability();
      return capability.gameSessionUriSan().equals(peer.uri())
          && capability.gameSessionLeafSha256().equals(certificate.leafSha256());
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  /** Returns the owner-qualified immutable capability for this exact installed scope. */
  public Capability requireCurrentCapability() {
    byte[] capabilityBytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            capabilityPath, MAX_CAPABILITY_BYTES, ReceiverUnavailableException::new);
    var capability = RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(capabilityBytes);
    var owner = materializer.current().orElseThrow(ReceiverUnavailableException::new);
    var servingApi = api.current();
    if (!MessageDigest.isEqual(capabilitySha256, sha256(capabilityBytes))
        || !runId.equals(capability.runId())
        || !project.equals(capability.composeProjectName())
        || !("spiffe://firemud/ns/" + namespace + "/sa/game-session-service")
            .equals(capability.gameSessionUriSan())
        || !sameScope(
            servingApi,
            owner.environmentId(),
            owner.clusterId(),
            owner.namespace(),
            owner.expectedClusterIncarnationUid(),
            owner.expectedNamespaceUid())) {
      throw new ReceiverUnavailableException();
    }
    return capability;
  }

  public void requireHarnessBinding(Binding harness) {
    if (!sameScope(
        api.current(),
        harness.environmentId(),
        harness.clusterId(),
        harness.namespace(),
        harness.expectedClusterIncarnationUid(),
        harness.expectedNamespaceUid())) {
      throw new ReceiverUnavailableException();
    }
  }

  private boolean sameScope(
      ParsedBinding binding,
      String environment,
      String cluster,
      String bindingNamespace,
      String clusterUid,
      String namespaceUid) {
    return namespace.equals(binding.namespace())
        && namespace.equals(bindingNamespace)
        && environment.equals(binding.environmentId())
        && cluster.equals(binding.clusterId())
        && clusterUid.equals(binding.expectedClusterIncarnationUid())
        && namespaceUid.equals(binding.expectedNamespaceUid());
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException unavailable) {
      throw new ReceiverUnavailableException();
    }
  }
}
