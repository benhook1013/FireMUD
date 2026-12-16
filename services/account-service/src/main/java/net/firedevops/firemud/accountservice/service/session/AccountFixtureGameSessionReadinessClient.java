package net.firedevops.firemud.accountservice.service.session;

import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import net.firedevops.firemud.account.v1.ReadinessProbeCoordinates;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessProbeOwnerWorkloadGuard;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.service.impl.AccountJwtReadinessProbeOwnerGrpcService;
import net.firedevops.firemud.accountservice.service.session.AccountMountedJwtSignerBundle.ProbeKind;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcPodServerTrustManager;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.gamesession.v1.GameSessionJwtReadinessReceiverServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ReceiveReadinessProbeRequest;
import net.firedevops.firemud.gamesession.v1.ReceiveReadinessProbeResponse;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Explicit pre-v1 fixture caller: dial the observed Pod but authenticate its provisioned DNS SAN.
 */
public final class AccountFixtureGameSessionReadinessClient
    extends AccountJwtReadinessReceiverInvocationPort {
  private final PreV1GateWaivers fixture;
  private final String fixtureNamespace;
  private final String fixtureDnsAuthority;
  private final Path certificate;
  private final Path key;
  private final X509ExtendedTrustManager trust;

  public AccountFixtureGameSessionReadinessClient(
      PreV1GateWaivers fixture,
      String fixtureNamespace,
      String fixtureDnsAuthority,
      Path certificate,
      Path key,
      Path caBundle)
      throws GeneralSecurityException, IOException {
    this.fixture = Objects.requireNonNull(fixture);
    if (!fixture.enabled()
        || !GrpcPeerIdentity.isValidNamespace(fixtureNamespace)
        || !("game-session-service." + fixtureNamespace + ".svc.cluster.local")
            .equals(fixtureDnsAuthority)) {
      throw new IllegalArgumentException("Explicit Game Session fixture trust is required");
    }
    this.fixtureNamespace = fixtureNamespace;
    this.fixtureDnsAuthority = fixtureDnsAuthority;
    this.certificate = Objects.requireNonNull(certificate);
    this.key = Objects.requireNonNull(key);
    var store = KeyStore.getInstance(KeyStore.getDefaultType());
    store.load(null, null);
    try (var input = Files.newInputStream(caBundle)) {
      int index = 0;
      for (var root : CertificateFactory.getInstance("X.509").generateCertificates(input)) {
        store.setCertificateEntry("fixture-ca-" + index++, root);
      }
      if (index == 0) {
        throw new IllegalArgumentException("Fixture serving CA is required");
      }
    }
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(store);
    if (factory.getTrustManagers().length != 1
        || !(factory.getTrustManagers()[0] instanceof X509ExtendedTrustManager verifier)) {
      throw new IllegalStateException("Fixture CA verifier is unavailable");
    }
    trust = verifier;
  }

  /** Supplies read-only owner/metadata RPCs to an explicitly composed fixture server. */
  public static BindableService explicitOwnerRegistration(
      PreV1GateWaivers fixture,
      String namespace,
      AccountJwtReadinessProbeService probes,
      AccountJwtValidatorInventorySource inventory,
      AccountJwtJwksTrustedSource jwks,
      AccountJwtSignerMaterializerTrustBinding materializerTrust,
      AccountJwtJwksApiBinding apiBinding) {
    if (!Objects.requireNonNull(fixture).enabled()) {
      throw new IllegalStateException("Explicit pre-v1 Account readiness fixture is required");
    }
    var guard =
        new AccountJwtReadinessProbeOwnerWorkloadGuard(materializerTrust, apiBinding, namespace);
    var mapper = new AccountJwtReadinessProbeOwnerProtoMapper();
    var owner = new AccountJwtReadinessProbeOwnerService(probes, materializerTrust, guard, mapper);
    var metadata =
        new AccountJwtReadinessReceiverMetadataService(
            probes, inventory, jwks, guard, materializerTrust, mapper, Clock.systemUTC());
    return () ->
        ServerInterceptors.intercept(
            new AccountJwtReadinessProbeOwnerGrpcService(owner, metadata),
            new GrpcPeerIdentityInterceptor());
  }

  @Override
  public void requireAvailable() {
    if (!fixture.enabled()
        || !Files.isReadable(certificate)
        || !Files.isReadable(key)
        || TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new ReceiverUnavailableException();
    }
  }

  @Override
  public AuthenticatedAcceptance invoke(Invocation invocation) {
    requireAvailable();
    var target = invocation.target();
    target.requireRoutablePodIdentity();
    String uri = "spiffe://firemud/ns/" + fixtureNamespace + "/sa/game-session-service";
    if (!target.namespace().equals(fixtureNamespace)
        || !target.canonicalServiceUri().orElseThrow().equals(uri)) {
      throw new ReceiverUnavailableException();
    }
    var endpoint = target.exactPodEndpoint().orElseThrow();
    String pin = target.podLeafSpkiSha256().orElseThrow();
    var coordinates = coordinates(invocation);
    ManagedChannel channel = null;
    try {
      var tls =
          GrpcSslContexts.forClient()
              .trustManager(new GrpcPodServerTrustManager(trust, uri, pin))
              .keyManager(certificate.toFile(), key.toFile())
              .build();
      channel =
          NettyChannelBuilder.forAddress(target.podIp(), endpoint.getPort())
              .overrideAuthority(fixtureDnsAuthority)
              .sslContext(tls)
              .disableRetry()
              .build();
      var result =
          GameSessionJwtReadinessReceiverServiceGrpc.newBlockingStub(channel)
              .withDeadlineAfter(5, TimeUnit.SECONDS)
              .receiveReadinessProbe(
                  ReceiveReadinessProbeRequest.newBuilder()
                      .setSchemaVersion(1)
                      .setCoordinates(coordinates)
                      .setCompactJwt(invocation.compactJwt())
                      .build());
      return acceptance(invocation, coordinates, result);
    } catch (RuntimeException | javax.net.ssl.SSLException unavailable) {
      throw new ReceiverUnavailableException();
    } finally {
      if (channel != null) {
        channel.shutdownNow();
      }
    }
  }

  static AuthenticatedAcceptance acceptance(
      Invocation invocation,
      ReadinessProbeCoordinates coordinates,
      ReceiveReadinessProbeResponse result) {
    var target = invocation.target();
    var binding = AccountJwtReadinessProbeOwnerProtoMapper.toPodBinding(target);
    var identity = result.getReceiverIdentity();
    var expected =
        invocation.expectation() == ProbeExpectation.ACCEPT
            ? ReceiveReadinessProbeResponse.ObservationOutcome.VERIFIED
            : ReceiveReadinessProbeResponse.ObservationOutcome.INAPPLICABLE_REJECT;
    if (result.getSchemaVersion() != 1
        || !result.getUnknownFields().asMap().isEmpty()
        || !result.getCoordinates().equals(coordinates)
        || !result.getCompactTokenSha256().equals(invocation.compactTokenSha256())
        || !result.getVerifiedKeyId().equals(invocation.targetKid())
        || !result.getAccountPodTarget().equals(binding)
        || result.getOutcome() != expected
        || result.getObservedAtEpochSeconds() < invocation.issuedAtEpochSecond()
        || result.getObservedAtEpochSeconds() >= invocation.expiresAtEpochSecond()
        || !identity.getUnknownFields().asMap().isEmpty()
        || !identity.getSourceInventoryRevision().equals(binding.getInventoryBindingRevision())
        || !identity.getSourceInventoryDigest().equals(binding.getInventorySnapshotDigest())
        || !identity.getValidatorId().equals(binding.getValidatorId())
        || !identity.getDeploymentUid().equals(binding.getDeploymentUid())
        || !identity.getPodUid().equals(binding.getPodUid())
        || !identity.getPodIp().equals(binding.getPodIp())
        || !identity.getDirectPodEndpoint().equals(binding.getDirectPodEndpoint())
        || !identity.getCanonicalServiceUri().equals(binding.getCanonicalServiceUri())
        || !identity.getImage().equals(binding.getImage())
        || !identity.getVerifierConfigSha256().equals(binding.getVerifierConfigSha256())
        || !identity.getApplicabilityMatrixDigest().equals(binding.getApplicabilityMatrixDigest())
        || !identity.getServerLeafSpkiSha256().equals(binding.getServerLeafSpkiSha256())) {
      throw new ReceiverUnavailableException();
    }
    return authenticatedAcceptance(
        identity.getPodUid(),
        identity.getDirectPodEndpoint(),
        identity.getImage(),
        identity.getVerifierConfigSha256(),
        identity.getCanonicalServiceUri(),
        identity.getServerLeafSpkiSha256(),
        invocation.jti(),
        result.getCompactTokenSha256(),
        result.getVerifiedKeyId(),
        invocation.expectation(),
        result.getObservedAtEpochSeconds());
  }

  static ReadinessProbeCoordinates coordinates(Invocation x) {
    var b =
        ReadinessProbeCoordinates.newBuilder()
            .setRotationOperationId(x.rotationOperationId().toString())
            .setOperationDigest(x.operationDigest())
            .setPlanDigest(x.planDigest())
            .setPlanVersion(x.planVersion())
            .setRegistryVersion(x.registryVersion())
            .setValidatorId(x.validatorId())
            .setTokenProfile(x.tokenProfile())
            .setAudience(x.audience())
            .setProbeKind(
                x.probeKind() == ProbeKind.CANARY
                    ? ReadinessProbeCoordinates.ProbeKind.CANARY
                    : ReadinessProbeCoordinates.ProbeKind.REPRESENTATIVE)
            .setExpectedOutcome(
                x.expectation() == ProbeExpectation.ACCEPT
                    ? ReadinessProbeCoordinates.ExpectedOutcome.ACCEPT
                    : ReadinessProbeCoordinates.ExpectedOutcome.INAPPLICABLE_REJECT)
            .setJti(x.jti().toString())
            .setEntryVersion(x.sourceEntryVersion())
            .setTargetGeneration(x.targetGeneration())
            .setTargetKid(x.targetKid())
            .setIssuedAtEpochSeconds(x.issuedAtEpochSecond())
            .setExpiresAtEpochSeconds(x.expiresAtEpochSecond())
            .setPlanExpiresAtEpochSeconds(x.planExpiresAtEpochSecond());
    if (x.expectedActiveGeneration().isPresent()) {
      b.setExpectedActiveState(ReadinessProbeCoordinates.ExpectedActiveState.PRESENT)
          .setExpectedActiveGeneration(x.expectedActiveGeneration().orElseThrow())
          .setExpectedActiveKid(x.expectedActiveKid().orElseThrow());
    } else {
      b.setExpectedActiveState(ReadinessProbeCoordinates.ExpectedActiveState.ABSENT);
    }
    return b.build();
  }
}
