package net.firedevops.firemud.accountservice.service.session;

import io.grpc.CallCredentials;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import java.net.URI;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.account.v1.AccountFixtureJwtReadinessReceiverServiceGrpc;
import net.firedevops.firemud.account.v1.GetCurrentReadinessProbeOwnerResponse;
import net.firedevops.firemud.account.v1.ReceiveOwnPodReadinessProbeRequest;
import net.firedevops.firemud.account.v1.ReceiveOwnPodReadinessProbeResponse;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.PodTarget;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ProbeExpectation;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;

/** Explicit, unregistered client for a verified fixture installer. */
final class AccountFixtureOwnPodReadinessClient {
  private final SslContext fixtureClientTls;
  private final Clock clock;

  AccountFixtureOwnPodReadinessClient(SslContext fixtureClientTls, Clock clock) {
    this.fixtureClientTls = Objects.requireNonNull(fixtureClientTls);
    this.clock = Objects.requireNonNull(clock);
  }

  ReceiveOwnPodReadinessProbeResponse receive(
      PodTarget target, ReceiveOwnPodReadinessProbeRequest request) {
    target.requireRoutablePodIdentity();
    String uri = target.canonicalServiceUri().orElseThrow();
    if (!"account-service".equals(target.validatorId())
        || target.expectation() != ProbeExpectation.ACCEPT
        || !uri.equals("spiffe://firemud/ns/" + target.namespace() + "/sa/account-service")) {
      throw new ReceiverUnavailableException();
    }
    URI endpoint = target.exactPodEndpoint().orElseThrow();
    ManagedChannel channel =
        NettyChannelBuilder.forAddress(target.podIp(), endpoint.getPort())
            .sslContext(fixtureClientTls)
            .overrideAuthority(authority(target.namespace()))
            .build();
    try {
      var result =
          AccountFixtureJwtReadinessReceiverServiceGrpc.newBlockingStub(channel)
              // The receiver re-reads Pod evidence, and one Kubernetes read may take 8 seconds.
              .withDeadlineAfter(15, TimeUnit.SECONDS)
              .withCallCredentials(
                  new PodPin(uri, target.podLeafSpkiSha256().orElseThrow()).credentials())
              .receiveOwnPodReadinessProbe(request);
      validate(target, request, result, clock.instant().getEpochSecond());
      return result;
    } finally {
      channel.shutdownNow();
    }
  }

  static String authority(String namespace) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new ReceiverUnavailableException();
    }
    return "account-service." + namespace + ".svc.cluster.local";
  }

  static void validate(
      PodTarget target,
      ReceiveOwnPodReadinessProbeRequest sent,
      ReceiveOwnPodReadinessProbeResponse result,
      long now) {
    var expected = sent.getExactProbe();
    var observed = result.getVerifiedOwner();
    var coords = expected.getExpectedCoordinates();
    if (target.expectation() != ProbeExpectation.ACCEPT
        || !observed.getOwnerRecordFound()
        || observed.getSchemaVersion() != expected.getSchemaVersion()
        || observed.getCurrentState() != GetCurrentReadinessProbeOwnerResponse.ProbeState.ISSUED
        || !observed.getCurrentCoordinates().equals(coords)
        || !observed.getCompactTokenSha256().equals(expected.getCompactTokenSha256())
        || !result.getVerifiedKid().equals(coords.getTargetKid())
        || result.getObservedAtEpochSeconds() < coords.getIssuedAtEpochSeconds()
        || result.getObservedAtEpochSeconds() >= coords.getExpiresAtEpochSeconds()
        || result.getObservedAtEpochSeconds() > now + 5
        || !observed
            .getCurrentPodTarget()
            .equals(AccountJwtReadinessProbeOwnerProtoMapper.toPodBinding(target))
        || !result.getUnknownFields().asMap().isEmpty()
        || !observed.getUnknownFields().asMap().isEmpty()) {
      throw new ReceiverUnavailableException();
    }
  }

  /** gRPC does not release request bytes until this TLS-session check accepts. */
  private record PodPin(String uri, String spki) {
    CallCredentials credentials() {
      return new CallCredentials() {
        @Override
        public void applyRequestMetadata(
            RequestInfo info, Executor executor, MetadataApplier applier) {
          boolean matched = false;
          try {
            var tls = info.getTransportAttrs().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (GrpcPeerIdentity.fromSslSession(tls)
                    .filter(peer -> uri.equals(peer.uri()))
                    .isPresent()
                && tls.getPeerCertificates()[0] instanceof X509Certificate leaf) {
              byte[] digest =
                  MessageDigest.getInstance("SHA-256").digest(leaf.getPublicKey().getEncoded());
              matched = MessageDigest.isEqual(HexFormat.of().parseHex(spki), digest);
            }
          } catch (Exception ignored) {
            // Missing or unreadable TLS evidence cannot authorize request delivery.
          }
          if (matched) {
            applier.apply(new Metadata());
          } else {
            applier.fail(Status.UNAUTHENTICATED);
          }
        }
      };
    }
  }
}
