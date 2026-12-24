package net.firedevops.firemud.gamesession.client;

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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.OrdinaryLookServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.ResolveOrdinaryLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveOrdinaryLookResponse;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real loopback mTLS; Game Logic's answer is a stand-in. */
class OrdinaryLookClientMtlsTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/playable-dev/sa/";
  private static final String TENANT = "11111111-1111-4111-8111-111111111111";
  private static final String GAME = "22222222-2222-4222-8222-222222222222";
  private static final String MARKER = TENANT + ":" + GAME + ":R-7";
  private static final UUID REGION = UUID.randomUUID();
  @TempDir Path directory;
  private final AtomicReference<ResolveOrdinaryLookRequest> received = new AtomicReference<>();
  private volatile LookResult answer = answer();

  @Test
  void acceptsOnlyGameLogicsAnswerAboutTheAdmittedInstance() throws Exception {
    withClient(
        "game-logic-service",
        client -> {
          assertThat(client.look(placement(), REGION, "", deadline())).isEqualTo(answer());
          var room = received.get().getRoom();
          assertThat(room.getPlacement()).isEqualTo(placement());
          assertThat(room.getOperationalRegionUuid()).isEqualTo(REGION.toString());

          List<UnaryOperator<LookResult>> changes =
              List.of(
                  look ->
                      look.toBuilder()
                          .setRoomInstance(
                              look.getRoomInstance().toBuilder().setGameInstanceId(TENANT))
                          .build(),
                  look ->
                      look.toBuilder()
                          .setRoomInstance(
                              look.getRoomInstance().toBuilder().setRoomInstanceId("7"))
                          .build(),
                  look -> look.toBuilder().setEntitySnapshotId("another").build(),
                  look -> look.toBuilder().clearRoomName().build());
          for (var change : changes) {
            answer = change.apply(answer());
            assertThatThrownBy(() -> client.look(placement(), REGION, "", deadline()))
                .isInstanceOf(IllegalStateException.class);
          }
        });
  }

  @Test
  void refusesFixtureEvidenceBeforeAnyCall() throws Exception {
    withClient(
        "game-logic-service",
        client -> {
          var fixture =
              placement().toBuilder()
                  .setExpectedTarget(
                      placement().getExpectedTarget().toBuilder()
                          .setFixturePolicySeal(
                              PreseededActorAssignmentFixturePolicySeal.getDefaultInstance()))
                  .build();
          assertThatThrownBy(() -> client.look(fixture, REGION, "", deadline()))
              .isInstanceOf(IllegalStateException.class);
          assertThat(received.get()).isNull();
        });
  }

  @Test
  void refusesAnotherServiceBehindTheSameAddress() throws Exception {
    withClient(
        "world-management-service",
        client -> {
          assertThatThrownBy(() -> client.look(placement(), REGION, "", deadline()))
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
                new OrdinaryLookServiceGrpc.OrdinaryLookServiceImplBase() {
                  @Override
                  public void resolveOrdinaryLook(
                      ResolveOrdinaryLookRequest request,
                      StreamObserver<ResolveOrdinaryLookResponse> observer) {
                    received.set(request);
                    observer.onNext(
                        ResolveOrdinaryLookResponse.newBuilder().setLook(answer).build());
                    observer.onCompleted();
                  }
                })
            .build()
            .start();
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameLogicService("127.0.0.1:" + listener.getPort());
    try (var client =
        new OrdinaryLookClient(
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

  private static CanonicalInitialPlayerLocationRequest placement() {
    return CanonicalInitialPlayerLocationRequest.newBuilder()
        .setSchemaVersion(1)
        .setExpectedTarget(
            PreseededActorAssignmentExpectedTarget.newBuilder()
                .setCanonicalTenantUuid(TENANT)
                .setGameInstanceId(GAME))
        .build();
  }

  private static LookResult answer() {
    return LookResult.newBuilder()
        .setRoomName("Mill Pond")
        .setRoomInstance(
            RoomInstanceRef.newBuilder()
                .setTenantId(TENANT)
                .setGameInstanceId(GAME)
                .setRoomInstanceId("R-7"))
        .setWorldSnapshotId(MARKER)
        .setEntitySnapshotId(MARKER)
        .setLookSnapshotId(MARKER)
        .build();
  }

  private interface Use {
    void accept(OrdinaryLookClient client) throws Exception;
  }
}
