package net.firedevops.firemud.gamesession.client;

import static net.firedevops.firemud.common.command.RegionCommandExamples.LOOK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Deadline;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksResponse;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real loopback mTLS; Game Logic's answer is a stand-in. */
class RegionLookClientMtlsTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/playable-dev/sa/";
  @TempDir Path directory;
  private final AtomicReference<ResolveRegionLookRequest> received = new AtomicReference<>();
  private final ResolveRegionLookResponse answer = ResolveRegionLookResponse.getDefaultInstance();

  @Test
  void sendsTheWholeReadToGameLogicOnly() throws Exception {
    withClient(
        "game-logic-service",
        client -> {
          assertThat(client.look(LOOK, deadline())).isEqualTo(answer);
          assertThat(received.get()).isEqualTo(LOOK);
        });
  }

  @Test
  void aFullBatchFitsInOneCall() throws Exception {
    var look = LOOK.toBuilder().setPreferredLocale("x".repeat(128)).build();
    var batch =
        ResolveRegionLooksRequest.newBuilder()
            .addAllLooks(Collections.nCopies(RegionLookEvidence.MAX_BATCH, look))
            .build();
    withClient(
        "game-logic-service",
        client ->
            assertThat(client.looks(batch, deadline()).getAnswersList())
                .containsOnly(answer)
                .hasSize(RegionLookEvidence.MAX_BATCH));
  }

  @Test
  void refusesAnotherServiceBehindTheSameAddress() throws Exception {
    withClient(
        "world-management-service",
        client -> {
          assertThatThrownBy(() -> client.look(LOOK, deadline()))
              .isInstanceOf(StatusRuntimeException.class);
          assertThat(received.get()).isNull();
        });
  }

  private void withClient(String server, Use use) throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "look-client-test-ca",
            new IdentitySpec("server", WORKLOAD + server, true),
            new IdentitySpec("client", WORKLOAD + "game-session-service", false));
    var identity = pki.identity("server");
    Server listener =
        NettyServerBuilder.forPort(0)
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                    .trustManager(pki.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(
                new RegionPlanningServiceGrpc.RegionPlanningServiceImplBase() {
                  @Override
                  public void resolveRegionLook(
                      ResolveRegionLookRequest request,
                      StreamObserver<ResolveRegionLookResponse> observer) {
                    received.set(request);
                    observer.onNext(answer);
                    observer.onCompleted();
                  }

                  @Override
                  public void resolveRegionLooks(
                      ResolveRegionLooksRequest request,
                      StreamObserver<ResolveRegionLooksResponse> observer) {
                    observer.onNext(
                        ResolveRegionLooksResponse.newBuilder()
                            .addAllAnswers(Collections.nCopies(request.getLooksCount(), answer))
                            .build());
                    observer.onCompleted();
                  }
                })
            .build()
            .start();
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameLogicService("127.0.0.1:" + listener.getPort());
    try (var client =
        new RegionLookClient(
            endpoints,
            pki.clientProperties(directory, pki.identity("client")),
            new GrpcChannelFactory())) {
      client.init();
      use.accept(client);
    } finally {
      listener.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static Deadline deadline() {
    return Deadline.after(5, TimeUnit.SECONDS);
  }

  private interface Use {
    void accept(RegionLookClient client) throws Exception;
  }
}
