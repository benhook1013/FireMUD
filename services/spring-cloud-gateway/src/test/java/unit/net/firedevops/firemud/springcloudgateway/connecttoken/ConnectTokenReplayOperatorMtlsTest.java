package net.firedevops.firemud.springcloudgateway.connecttoken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import java.net.ServerSocket;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.Readiness;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract.State;
import net.firedevops.firemud.gateway.v1.ConnectTokenReplayOperatorServiceGrpc;
import net.firedevops.firemud.gateway.v1.ConnectTokenReplayOperatorServiceGrpc.ConnectTokenReplayOperatorServiceBlockingStub;
import net.firedevops.firemud.gateway.v1.ReadReplayAdmissionRequest;
import net.firedevops.firemud.gateway.v1.ReopenReplayAdmissionRequest;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki;
import org.junit.jupiter.api.Test;

/** Real loopback mTLS for the operator listener that opens browser admission; Redis is mocked. */
class ConnectTokenReplayOperatorMtlsTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/playable-dev/sa/";
  private static final String RUN_ID = "a".repeat(40);
  private final ConnectTokenReplayOwner owner = mock(ConnectTokenReplayOwner.class);

  @Test
  void onlyTheDedicatedOperatorCertificateReadsAndReopensAdmission() throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "replay-operator-test-ca",
            new IdentitySpec("gateway", WORKLOAD + "spring-cloud-gateway", true),
            new IdentitySpec("operator", WORKLOAD + "playable-dev-installation-operator", false),
            new IdentitySpec("account", WORKLOAD + "account-service", false),
            new IdentitySpec(
                "other-namespace",
                "spiffe://firemud/ns/dev/sa/playable-dev-installation-operator",
                false),
            new IdentitySpec("unnamed", null, false));
    when(owner.observe())
        .thenReturn(new Readiness(State.QUARANTINED, 7, 1_000, 1, 41_000, 0, RUN_ID));
    when(owner.reopen(eq(7L), any()))
        .thenReturn(new Readiness(State.OPEN, 7, 1_000, 1, 41_000, 42_000, RUN_ID));
    Server server =
        ConnectTokenReplayOperatorRegistration.createUnstarted(
                "playable-dev",
                address(),
                pki.keyManagerFactory(pki.identity("gateway")),
                pki.trustManagerFactory(),
                owner)
            .start();
    try {
      var read = ReadReplayAdmissionRequest.newBuilder().setSchemaVersion(1).build();
      for (String denied : new String[] {"account", "other-namespace", "unnamed"}) {
        assertDenied(pki, denied, server, stub -> stub.readReplayAdmission(read));
      }
      var token = new Metadata();
      token.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer x");
      assertDenied(
          pki,
          "operator",
          server,
          stub ->
              stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(token))
                  .readReplayAdmission(read));
      verifyNoInteractions(owner);

      var quarantined = call(pki, "operator", server, stub -> stub.readReplayAdmission(read));
      assertThat(quarantined.getOpen()).isFalse();
      assertThat(quarantined.getFence()).isEqualTo(7);
      assertThat(quarantined.getQuarantineUntilEpochMillis()).isEqualTo(41_000);
      var reopen =
          ReopenReplayAdmissionRequest.newBuilder()
              .setSchemaVersion(1)
              .setOperatorOperationId(UUID.randomUUID().toString())
              .setExpectedFence(quarantined.getFence())
              .build();
      assertThat(
              call(pki, "operator", server, stub -> stub.reopenReplayAdmission(reopen)).getOpen())
          .isTrue();
    } finally {
      server.shutdownNow();
      assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static void assertDenied(
      Pki pki,
      String alias,
      Server server,
      Function<ConnectTokenReplayOperatorServiceBlockingStub, ?> operation) {
    assertThatThrownBy(() -> call(pki, alias, server, operation))
        .as(alias)
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            refused ->
                assertThat(refused.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED));
  }

  private static String address() throws Exception {
    try (var socket = new ServerSocket(0)) {
      return "127.0.0.1:" + socket.getLocalPort();
    }
  }

  private static <T> T call(
      Pki pki,
      String alias,
      Server server,
      Function<ConnectTokenReplayOperatorServiceBlockingStub, T> operation)
      throws Exception {
    var identity = pki.identity(alias);
    ManagedChannel channel =
        NettyChannelBuilder.forAddress("localhost", server.getPort())
            .sslContext(
                GrpcSslContexts.forClient()
                    .trustManager(pki.caCertificate())
                    .keyManager(identity.privateKey(), identity.certificate())
                    .build())
            .build();
    try {
      return operation.apply(
          ConnectTokenReplayOperatorServiceGrpc.newBlockingStub(channel)
              .withDeadlineAfter(10, TimeUnit.SECONDS));
    } finally {
      channel.shutdownNow();
      channel.awaitTermination(5, TimeUnit.SECONDS);
    }
  }
}
