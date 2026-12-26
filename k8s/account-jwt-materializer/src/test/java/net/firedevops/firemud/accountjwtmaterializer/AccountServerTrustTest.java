package net.firedevops.firemud.accountjwtmaterializer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.account.v1.AccountJwtSignerMaterializationServiceGrpc;
import net.firedevops.firemud.account.v1.EnrollBootstrapRequest;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Identity;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Real TLS handshakes of the materializer's gRPC client with an Account server. */
class AccountServerTrustTest {
  private static final String ACCOUNT = "account-service";
  private static final String WORLD = "world-management-service";
  private static final String ACCOUNT_NAME = "account-service.playable-dev.svc.cluster.local";
  private static Pki pki;

  @BeforeAll
  static void issue() throws Exception {
    pki =
        LoopbackMtlsTestPki.createWorkloadsInProcess(
            "materializer-test", "playable-dev", ACCOUNT, WORLD, "account-jwt-materializer");
  }

  @Test
  void reachesThePinnedAccountServer() throws Exception {
    // An unimplemented method is an answer, so the connection was made.
    assertEquals(Status.Code.UNIMPLEMENTED, call(ACCOUNT, ACCOUNT, ACCOUNT_NAME));
  }

  @Test
  void refusesAnotherKeyServiceOrName() throws Exception {
    assertEquals(Status.Code.UNAVAILABLE, call(ACCOUNT, WORLD, ACCOUNT_NAME));
    assertEquals(
        Status.Code.UNAVAILABLE,
        call(WORLD, WORLD, "world-management-service.playable-dev.svc.cluster.local"));
    assertEquals(Status.Code.UNAVAILABLE, call(ACCOUNT, ACCOUNT, "other.playable-dev.svc"));
  }

  @Test
  void refusesThePinnedAccountServerFromAnotherCa() throws Exception {
    var other = LoopbackMtlsTestPki.createWorkloadsInProcess("another-ca", "playable-dev", ACCOUNT);
    var account = other.identity(ACCOUNT);
    assertEquals(Status.Code.UNAVAILABLE, call(other, ACCOUNT, account, ACCOUNT_NAME, pki));
    // Only the trusted CA differs.
    assertEquals(Status.Code.UNIMPLEMENTED, call(other, ACCOUNT, account, ACCOUNT_NAME, other));
  }

  private static Status.Code call(String serving, String pinned, String name) throws Exception {
    return call(pki, serving, pki.identity(pinned), name, pki);
  }

  private static Status.Code call(
      Pki issuer, String serving, Identity pinned, String name, Pki trusted) throws Exception {
    var server =
        NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(
                            issuer.keyManagerFactory(issuer.identity(serving))))
                    .trustManager(pki.trustManagerFactory())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(
                new AccountJwtSignerMaterializationServiceGrpc
                    .AccountJwtSignerMaterializationServiceImplBase() {})
            .build()
            .start();
    var channel =
        NettyChannelBuilder.forAddress(server.getListenSockets().getFirst())
            .overrideAuthority(name)
            .sslContext(
                GrpcSslContexts.forClient()
                    .trustManager(AccountClient.serverTrustManager(binding(pinned), ca(trusted)))
                    .keyManager(pki.keyManagerFactory(pki.identity("account-jwt-materializer")))
                    .build())
            .build();
    try {
      var stub =
          AccountJwtSignerMaterializationServiceGrpc.newBlockingStub(channel)
              .withDeadlineAfter(10, TimeUnit.SECONDS);
      return assertThrows(
              StatusRuntimeException.class,
              () -> stub.enrollBootstrap(EnrollBootstrapRequest.getDefaultInstance()))
          .getStatus()
          .getCode();
    } finally {
      channel.shutdownNow();
      server.shutdownNow();
    }
  }

  private static ProtectedBinding.Binding binding(Identity pinned) throws Exception {
    var mapper = JsonMapper.builder().build();
    try (var source =
        AccountServerTrustTest.class.getResourceAsStream("/first-walk-binding.json")) {
      var binding = (ObjectNode) mapper.readTree(source);
      binding
          .putArray("accountServerSpkiSha256Pins")
          .add(
              HexFormat.of()
                  .formatHex(
                      MessageDigest.getInstance("SHA-256")
                          .digest(pinned.certificate().getPublicKey().getEncoded())));
      return ProtectedBinding.parse(mapper.writeValueAsBytes(binding));
    }
  }

  private static byte[] ca(Pki pki) throws Exception {
    return ("-----BEGIN CERTIFICATE-----\n"
            + Base64.getMimeEncoder().encodeToString(pki.caCertificate().getEncoded())
            + "\n-----END CERTIFICATE-----\n")
        .getBytes(StandardCharsets.US_ASCII);
  }
}
