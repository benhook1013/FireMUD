package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import io.grpc.Deadline;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.stub.StreamObserver;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.GameplayIssuerSourceResponse;
import net.firedevops.firemud.common.account.authority.AccountAuthoritySourceEventV1Codec;
import net.firedevops.firemud.common.account.authority.AccountAuthoritySourceEventV1Codec.IssuerPreimage;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class AccountGameplayIssuerSourceClientMtlsIntegrationTest {
  private static final String ISSUER = GameSessionAccountDelegationProfile.ISSUER;
  private static final String NAMESPACE = "issuer-proof";
  private static final String CALLER =
      "spiffe://firemud/ns/" + NAMESPACE + "/sa/game-session-service";

  @Test
  void verifiesTheAccountTransportAndRetainsTheExactIssuerBytes(@TempDir Path directory)
      throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "Account issuer client proof",
            new IdentitySpec(
                "account", "spiffe://firemud/ns/" + NAMESPACE + "/sa/account-service", true),
            new IdentitySpec("game-session", CALLER, false));
    var event =
        AccountAuthoritySourceEventV1Codec.sealIssuer(
            new IssuerPreimage(
                "current-issuer-event",
                "current-issuer-event",
                "account:auth-authority:v1:issuer/" + ISSUER,
                "1",
                ISSUER,
                "2",
                "2",
                "SIGNER_COMPROMISE"));
    var json = JsonMapper.builder().build();
    var projection = json.createObjectNode();
    projection.put("schemaVersion", "account-auth-issuer-generation-projection/v1");
    projection.put("issuerId", ISSUER);
    projection.put("issuerAuthGeneration", "2");
    projection.put("sourceVersion", "2");
    projection.put("outboxStreamKey", event.outboxStreamKey());
    projection.put("lastAppliedSourceOutboxSequence", event.outboxSequence());
    projection.put("lastAppliedSourceEventId", event.eventId());
    projection.put("lastAppliedSourceEventDigest", event.eventDigest());
    projection.put("sourceEvent", event.canonicalJson());
    ByteString checkpoint = ByteString.copyFromUtf8(json.writeValueAsString(projection));
    var advanced =
        GameplayIssuerSourceResponse.newBuilder()
            .setSchemaVersion(1)
            .setIssuerId(ISSUER)
            .setIssuerAuthGeneration("2")
            .setCanonicalProjectionUtf8(checkpoint)
            .setLatestIssuerEventUtf8(ByteString.copyFrom(event.canonicalJsonUtf8()))
            .build();
    var offered = new AtomicReference<>(advanced);
    var observedPeer = new AtomicReference<GrpcPeerIdentity>();
    var service =
        new GameplayIssuerSourceReadServiceGrpc.GameplayIssuerSourceReadServiceImplBase() {
          @Override
          public void readGameplayIssuerSource(
              Empty request, StreamObserver<GameplayIssuerSourceResponse> observer) {
            observedPeer.set(GrpcPeerIdentity.current());
            observer.onNext(offered.get());
            observer.onCompleted();
          }
        };
    var server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder.forServer(
                            pki.keyManagerFactory(pki.identity("account"))))
                    .trustManager(pki.trustManagerFactory())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(ServerInterceptors.intercept(service, new GrpcPeerIdentityInterceptor()))
            .build()
            .start();
    try {
      var endpoints = new ServiceEndpointsProperties();
      endpoints.setAccountService("127.0.0.1:" + server.getPort());
      try (var client =
          new AccountGameplayIssuerSourceClient(
              endpoints,
              pki.clientProperties(directory, pki.identity("game-session")),
              new GrpcChannelFactory(),
              NAMESPACE)) {
        client.init();
        var current = client.read(Deadline.after(5, TimeUnit.SECONDS));
        assertThat(observedPeer.get().uri()).isEqualTo(CALLER);
        assertThat(current.issuerAuthGeneration()).isEqualTo(BigInteger.TWO);
        assertThat(current.exactCheckpointBytes()).isEqualTo(checkpoint.toByteArray());
        assertThat(current.latestIssuerEventBytes()).isEqualTo(event.canonicalJsonUtf8());
        assertThat(current.latestIssuerEventDigest())
            .isEqualTo(
                CanonicalGameplayIssuerLayoutBootstrapRepository.sha256(event.canonicalJsonUtf8()))
            .isNotEqualTo(event.eventDigest());

        offered.set(advanced.toBuilder().setIssuerAuthGeneration("3").build());
        assertThatThrownBy(() -> client.read(Deadline.after(5, TimeUnit.SECONDS)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Account issuer projection differs from the current generation");
      }
    } finally {
      server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
    }
  }
}
