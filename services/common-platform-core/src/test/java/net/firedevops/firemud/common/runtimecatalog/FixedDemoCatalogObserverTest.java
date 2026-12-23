package net.firedevops.firemud.common.runtimecatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.EntityRuntimeFamilyCatalogReadServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.ReadEntityRuntimeFamilyCatalogRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadEntityRuntimeFamilyCatalogResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundResponse;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class FixedDemoCatalogObserverTest {
  private static final int CATALOG_LIMIT = 1024;
  private static final int LOOK_LIMIT =
      WorldRunOwnedFixtureLifecycleEvidence.MAX_CANONICAL_BYTES + 128;
  private static final String LOOPBACK = "127.0.0.1";
  private static final String GAME_LOGIC_URI = "spiffe://firemud/ns/dev/sa/game-logic-service";

  private final RecordingCatalog catalog = new RecordingCatalog();
  private Server server;
  private ManagedChannel channel;

  @AfterEach
  void stopObserver() throws InterruptedException {
    if (channel != null) channel.shutdownNow();
    if (server != null) server.shutdownNow();
    if (channel != null) channel.awaitTermination(5, TimeUnit.SECONDS);
    if (server != null) server.awaitTermination(5, TimeUnit.SECONDS);
  }

  @Test
  void installedLookAndCatalogKeepTheirOwnRequestBounds() throws Exception {
    var receivedLook = new AtomicReference<ReadRunOwnedFixtureGroundRequest>();
    var lookPeer = new AtomicReference<GrpcPeerIdentity>();
    var look =
        new RunOwnedFixtureLookEntityServiceGrpc.RunOwnedFixtureLookEntityServiceImplBase() {
          @Override
          public void readRunOwnedFixtureGround(
              ReadRunOwnedFixtureGroundRequest request,
              StreamObserver<ReadRunOwnedFixtureGroundResponse> observer) {
            receivedLook.set(request);
            lookPeer.set(GrpcPeerIdentity.current());
            observer.onNext(
                ReadRunOwnedFixtureGroundResponse.newBuilder().setRoom(request.getRoom()).build());
            observer.onCompleted();
          }
        };
    startObserver(List.of(catalog, look));

    var lookClient = RunOwnedFixtureLookEntityServiceGrpc.newBlockingStub(channel);
    var request = activeLookRequest();
    assertThat(request.getSerializedSize()).isGreaterThan(CATALOG_LIMIT).isLessThan(LOOK_LIMIT);
    assertThat(
            lookClient
                .withDeadlineAfter(5, TimeUnit.SECONDS)
                .readRunOwnedFixtureGround(request)
                .getRoom())
        .isEqualTo(request.getRoom());
    assertThat(lookPeer.get()).isEqualTo(GrpcPeerIdentity.parseUri(GAME_LOGIC_URI).orElseThrow());

    verifyCatalogBound();

    // The tag and three-byte length put the serialized message one byte over the limit.
    var oversizedLook =
        ReadRunOwnedFixtureGroundRequest.newBuilder()
            .setWorldFixtureLifecycle(ByteString.copyFrom(new byte[LOOK_LIMIT - 3]))
            .build();
    assertThat(oversizedLook.getSerializedSize()).isEqualTo(LOOK_LIMIT + 1);
    assertStatus(
        () ->
            lookClient
                .withDeadlineAfter(5, TimeUnit.SECONDS)
                .readRunOwnedFixtureGround(oversizedLook),
        Status.Code.RESOURCE_EXHAUSTED);

    var callerHeader = new Metadata();
    callerHeader.put(
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer test");
    var callerClient =
        lookClient.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(callerHeader));
    assertStatus(
        () ->
            callerClient.withDeadlineAfter(5, TimeUnit.SECONDS).readRunOwnedFixtureGround(request),
        Status.Code.PERMISSION_DENIED);
    assertThat(receivedLook.get()).isEqualTo(request);
  }

  @Test
  void listenerWithoutLookRetainsTheCatalogTransportLimit() throws Exception {
    startObserver(List.of(catalog));
    verifyCatalogBound();
  }

  private void verifyCatalogBound() {
    var client = EntityRuntimeFamilyCatalogReadServiceGrpc.newBlockingStub(channel);
    var smallRequest =
        EntityRuntimeFamilyCatalogCodec.toRequest(
            new EntityRuntimeFamilyCatalog.Request(
                UUID.fromString("41000000-0000-4000-8000-000000000006"), "dev"));
    assertThat(
            client
                .withDeadlineAfter(5, TimeUnit.SECONDS)
                .readEntityRuntimeFamilyCatalog(smallRequest))
        .isEqualTo(ReadEntityRuntimeFamilyCatalogResponse.getDefaultInstance());

    // The tag and two-byte length put the serialized message one byte over the limit.
    var oversizedCatalog =
        ReadEntityRuntimeFamilyCatalogRequest.newBuilder()
            .addCanonicalRequestBytes(ByteString.copyFrom(new byte[CATALOG_LIMIT - 2]))
            .build();
    assertThat(oversizedCatalog.getSerializedSize()).isEqualTo(CATALOG_LIMIT + 1);
    assertStatus(
        () ->
            client
                .withDeadlineAfter(5, TimeUnit.SECONDS)
                .readEntityRuntimeFamilyCatalog(oversizedCatalog),
        Status.Code.RESOURCE_EXHAUSTED);
    assertThat(catalog.calls).hasValue(1);
  }

  private void startObserver(List<BindableService> owners) throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "fixed demo observer test CA",
            new IdentitySpec(
                "observer", "spiffe://firemud/ns/dev/sa/entity-management-service", true),
            new IdentitySpec("game-logic", GAME_LOGIC_URI, false));
    var identity = pki.identity("observer");
    var builder =
        NettyServerBuilder.forAddress(new InetSocketAddress(LOOPBACK, 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                    .trustManager(pki.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build());
    FixedDemoCatalogObserver.configureServer(builder, owners);
    server = builder.build().start();

    var client = pki.identity("game-logic");
    channel =
        NettyChannelBuilder.forAddress(LOOPBACK, server.getPort())
            .sslContext(
                GrpcSslContexts.forClient()
                    .trustManager(pki.caCertificate())
                    .keyManager(client.privateKey(), client.certificate())
                    .build())
            .build();
  }

  private static ReadRunOwnedFixtureGroundRequest activeLookRequest() {
    UUID tenant = UUID.fromString("41000000-0000-4000-8000-000000000001");
    UUID game = UUID.fromString("41000000-0000-4000-8000-000000000002");
    String provenance = digest('1');
    var evidence =
        new WorldRunOwnedFixtureLifecycleEvidence(
            new WorldCanonicalInstanceLifecycleEvidence.Request(
                1,
                UUID.fromString("41000000-0000-4000-8000-000000000003"),
                "dev",
                tenant,
                "demo",
                game,
                UUID.fromString("41000000-0000-4000-8000-000000000004"),
                "SHARED",
                true,
                "fixture-world-operation",
                UUID.fromString("41000000-0000-4000-8000-000000000005"),
                digest('2'),
                digest('3'),
                provenance),
            provenance,
            digest('4'),
            "ACTIVE",
            1,
            2);
    byte[] canonical = evidence.canonicalBytes();
    assertThat(WorldRunOwnedFixtureLifecycleEvidence.fromStored(canonical)).isEqualTo(evidence);
    return ReadRunOwnedFixtureGroundRequest.newBuilder()
        .setRoom(
            RoomInstanceRef.newBuilder()
                .setTenantId(tenant.toString())
                .setGameInstanceId(game.toString())
                .setRoomInstanceId("R-1"))
        .setWorldFixtureLifecycle(ByteString.copyFrom(canonical))
        .build();
  }

  private static String digest(char digit) {
    return "sha256:" + String.valueOf(digit).repeat(64);
  }

  private static void assertStatus(Runnable call, Status.Code expected) {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            error -> assertThat(error.getStatus().getCode()).isEqualTo(expected));
  }

  private static final class RecordingCatalog
      extends EntityRuntimeFamilyCatalogReadServiceGrpc
          .EntityRuntimeFamilyCatalogReadServiceImplBase {
    private final AtomicInteger calls = new AtomicInteger();

    @Override
    public void readEntityRuntimeFamilyCatalog(
        ReadEntityRuntimeFamilyCatalogRequest request,
        StreamObserver<ReadEntityRuntimeFamilyCatalogResponse> observer) {
      calls.incrementAndGet();
      observer.onNext(ReadEntityRuntimeFamilyCatalogResponse.getDefaultInstance());
      observer.onCompleted();
    }
  }
}
