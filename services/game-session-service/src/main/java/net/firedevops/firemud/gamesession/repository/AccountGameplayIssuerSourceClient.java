package net.firedevops.firemud.gamesession.repository;

import static net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerLayoutBootstrapRepository.sha256;

import com.google.protobuf.Empty;
import io.grpc.ManagedChannel;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceReadServiceGrpc.GameplayIssuerSourceReadServiceBlockingStub;
import net.firedevops.firemud.common.account.authority.AccountAuthoritySourceEventV1Codec;
import net.firedevops.firemud.common.account.authority.AccountAuthoritySourceEventV1Codec.IssuerEvent;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerLayoutBootstrapIntent.AccountIssuerSourceCheckpoint;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the Account-owned half of the current issuer state within its caller's deadline. */
final class AccountGameplayIssuerSourceClient
    extends AbstractReloadingBlockingGrpcClient<GameplayIssuerSourceReadServiceBlockingStub> {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final String expectedPeer;

  AccountGameplayIssuerSourceClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channels,
      String namespace) {
    super(
        endpoints,
        FileBackedGrpcMtlsPolicy.require(
            tlsProperties,
            "Gameplay issuer source",
            "Gameplay issuer source requires file-backed workload mTLS",
            "Gameplay issuer source requires workload mTLS"),
        channels,
        AccountGameplayIssuerSourceClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    expectedPeer = "spiffe://firemud/ns/" + namespace + "/sa/account-service";
  }

  void init() throws SSLException, IOException {
    initOnce("Account issuer source client was closed", "Account issuer source client has no stub");
  }

  AccountIssuerSourceCheckpoint read(Duration remaining) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "Issuer source read requires no ambient Game Session transaction");
    }
    long deadline = Objects.requireNonNull(remaining, "remaining").toNanos();
    if (deadline <= 0)
      throw new IllegalArgumentException("Issuer source read deadline has elapsed");
    var response =
        requireInitializedStub("Account issuer source is unavailable")
            .withDeadlineAfter(deadline, TimeUnit.NANOSECONDS)
            .withMaxInboundMessageSize(16 * 1024)
            .readGameplayIssuerSource(Empty.getDefaultInstance());
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !GameSessionAccountDelegationProfile.ISSUER.equals(response.getIssuerId())
        || !response.getIssuerAuthGeneration().matches("[1-9][0-9]{0,18}")
        || response.getCanonicalProjectionUtf8().isEmpty()
        || !response.getCanonicalProjectionUtf8().isValidUtf8()) {
      throw new IllegalStateException("Account returned an invalid issuer source");
    }
    var generation = BigInteger.valueOf(Long.parseLong(response.getIssuerAuthGeneration()));
    var projection = JSON.readTree(response.getCanonicalProjectionUtf8().toStringUtf8());
    byte[] checkpoint = response.getCanonicalProjectionUtf8().toByteArray();
    String stream = AccountAuthoritySourceEventV1Codec.EVENT_STREAM_PREFIX + "issuer/" + response.getIssuerId();
    if (!projection.isObject()
        || !hasText(projection, "schemaVersion", "account-auth-issuer-generation-projection/v1")
        || !hasText(projection, "issuerId", response.getIssuerId())
        || !hasText(projection, "outboxStreamKey", stream)
        || !hasText(projection, "issuerAuthGeneration", response.getIssuerAuthGeneration())
        || !hasText(projection, "sourceVersion", response.getIssuerAuthGeneration())) {
      throw new IllegalStateException("Account issuer projection differs from the current generation");
    }

    byte[] event = null;
    if (generation.equals(BigInteger.ONE)) {
      if (response.hasLatestIssuerEventUtf8()
          || projection.size() != 6
          || !hasText(projection, "lastAppliedSourceOutboxSequence", "0")) {
        throw new IllegalStateException("Invalid Account issuer baseline");
      }
    } else {
      var encodedEvent = response.getLatestIssuerEventUtf8();
      if (!response.hasLatestIssuerEventUtf8() || encodedEvent.isEmpty() || !encodedEvent.isValidUtf8()) {
        throw new IllegalStateException("Account issuer source lacks its exact retained event");
      }
      String eventText = encodedEvent.toStringUtf8();
      if (!(AccountAuthoritySourceEventV1Codec.verify(eventText) instanceof IssuerEvent issuerEvent)
          || !eventText.equals(issuerEvent.canonicalJson())
          || !response.getIssuerId().equals(issuerEvent.issuerId())
          || !response.getIssuerAuthGeneration().equals(issuerEvent.issuerAuthGeneration())
          || !issuerEvent.eventId().equals(issuerEvent.requestId())
          || projection.size() != 9
          || !hasText(projection, "lastAppliedSourceOutboxSequence", issuerEvent.outboxSequence())
          || !hasText(projection, "lastAppliedSourceEventId", issuerEvent.eventId())
          || !hasText(projection, "lastAppliedSourceEventDigest", issuerEvent.eventDigest())
          || !hasText(projection, "sourceEvent", eventText)) {
        throw new IllegalStateException("Account issuer event differs from the current checkpoint");
      }
      event = encodedEvent.toByteArray();
    }
    return new AccountIssuerSourceCheckpoint(
        response.getIssuerId(), generation, checkpoint, sha256(checkpoint), event,
        event == null ? null : sha256(event));
  }

  private static boolean hasText(JsonNode projection, String name, String expected) {
    return expected.equals(projection.path(name).textValue());
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getAccountService();
  }

  @Override
  protected String defaultTarget() {
    return "account-service:6565";
  }

  @Override
  protected GameplayIssuerSourceReadServiceBlockingStub buildStub(ManagedChannel channel) {
    return GameplayIssuerSourceReadServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(expectedPeer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(expectedPeer));
  }
}
