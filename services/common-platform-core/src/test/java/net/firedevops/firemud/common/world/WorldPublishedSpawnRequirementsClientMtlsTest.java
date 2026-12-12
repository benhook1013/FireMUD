package net.firedevops.firemud.common.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Identity;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldPublishedSpawnRequirementsRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldPublishedSpawnRequirementsResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldPublishedSpawnRequirementsReadServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Physical mTLS proof against a labeled transport-only World source double. */
class WorldPublishedSpawnRequirementsClientMtlsTest {
  private static final String NAMESPACE = "test";
  private static final String WORLD_URI = "spiffe://firemud/ns/test/sa/world-management-service";
  private static final String OTHER_WORLD_URI =
      "spiffe://firemud/ns/other-test/sa/world-management-service";
  private static final String WRONG_WORKLOAD_URI =
      "spiffe://firemud/ns/test/sa/game-design-service";
  private static final String ENTITY_URI = "spiffe://firemud/ns/test/sa/entity-management-service";
  private static final String WRONG_CLIENT_URI = "spiffe://firemud/ns/test/sa/game-session-service";

  @TempDir static Path tempDirectory;
  private static Pki pki;
  private Server server;
  private WorldPublishedSpawnRequirementsClient client;
  private AtomicInteger headers;
  private AtomicInteger bodies;

  @BeforeAll
  static void createTrustedCertificates() throws Exception {
    pki =
        LoopbackMtlsTestPki.createInProcess(
            "FireMUD spawn-requirements test CA",
            new IdentitySpec("world-server", WORLD_URI, true),
            new IdentitySpec("wrong-workload-server", WRONG_WORKLOAD_URI, true),
            new IdentitySpec("wrong-namespace-server", OTHER_WORLD_URI, true),
            new IdentitySpec("entity-client", ENTITY_URI, false),
            new IdentitySpec("wrong-client", WRONG_CLIENT_URI, false));
  }

  @AfterEach
  void stopTransport() throws Exception {
    TransactionSynchronizationManager.clear();
    if (client != null) {
      client.close();
      client = null;
    }
    if (server != null) {
      server.shutdownNow();
      assertThat(server.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
      server = null;
    }
  }

  @Test
  void ambientTransactionAndSynchronizationAreRejectedBeforeTransport() throws Exception {
    startServer(pki.identity("world-server"), Mode.EXACT);
    client = newClient(server, pki.identity("entity-client"));
    client.init();

    TransactionSynchronizationManager.setActualTransactionActive(true);
    assertThatThrownBy(() -> client.read(null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("World spawn-requirements transport must run outside SQL");
    assertThat(headers).hasValue(0);
    assertThat(bodies).hasValue(0);

    TransactionSynchronizationManager.clear();
    TransactionSynchronizationManager.initSynchronization();
    assertThatThrownBy(() -> client.read(null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("World spawn-requirements transport must run outside SQL");
    assertThat(headers).hasValue(0);
    assertThat(bodies).hasValue(0);
  }

  @Test
  void exactWorldPeerReturnsUnchangedSourceCarrierAndExactRequestId() throws Exception {
    var expected = WorldPublishedSpawnRequirementsGrpcCodecTest.evidence();
    startServer(pki.identity("world-server"), Mode.EXACT);
    client = newClient(server, pki.identity("entity-client"));
    client.init();

    var actual = client.read(expected.request());

    assertThat(actual).isEqualTo(expected);
    assertThat(actual.request().readRequestId()).isEqualTo(expected.request().readRequestId());
    assertThat(actual.familyCounts()).isEqualTo(expected.familyCounts());
    assertThat(actual.spawnRequirements()).isEqualTo(expected.spawnRequirements());
    assertThat(actual.generationRequirements()).isEqualTo(expected.generationRequirements());
    assertThat(headers).hasValue(1);
    assertThat(bodies).hasValue(1);
  }

  @Test
  void trustedWrongWorldWorkloadAndNamespaceReleaseNoRequestMetadataOrBody() throws Exception {
    var request = WorldPublishedSpawnRequirementsGrpcCodecTest.evidence().request();
    for (Identity identity :
        List.of(pki.identity("wrong-workload-server"), pki.identity("wrong-namespace-server"))) {
      startServer(identity, Mode.EXACT);
      client = newClient(server, pki.identity("entity-client"));
      client.init();
      assertThatThrownBy(() -> client.read(request))
          .isInstanceOf(StatusRuntimeException.class)
          .satisfies(exception ->
              assertThat(Status.fromThrowable(exception).getCode())
                  .isEqualTo(Status.Code.UNAUTHENTICATED));
      assertThat(headers).hasValue(0);
      assertThat(bodies).hasValue(0);
      stopTransport();
    }
  }

  @Test
  void rejectsChangedRequestReleaseGraphAndFamilyEvidenceAfterAuthenticatedRead() throws Exception {
    var request = WorldPublishedSpawnRequirementsGrpcCodecTest.evidence().request();
    for (Mode mode :
        List.of(
            Mode.CHANGED_REQUEST, Mode.CHANGED_RELEASE, Mode.CHANGED_GRAPH, Mode.CHANGED_FAMILY)) {
      startServer(pki.identity("world-server"), mode);
      client = newClient(server, pki.identity("entity-client"));
      client.init();
      assertThatThrownBy(() -> client.read(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("invalid published spawn-requirements evidence");
      assertThat(headers).hasValue(1);
      assertThat(bodies).hasValue(1);
      stopTransport();
    }
  }

  @Test
  void rejectsResponseAboveExplicitWireLimitAtGrpcTransport() throws Exception {
    var request = WorldPublishedSpawnRequirementsGrpcCodecTest.evidence().request();
    startServer(pki.identity("world-server"), Mode.OVERSIZED);
    client = newClient(server, pki.identity("entity-client"));
    client.init();

    assertThatThrownBy(() -> client.read(request))
        .isInstanceOf(StatusRuntimeException.class)
        .satisfies(exception ->
            assertThat(Status.fromThrowable(exception).getCode())
                .isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
    assertThat(headers).hasValue(1);
    assertThat(bodies).hasValue(1);
  }

  @Test
  void rejectsWrongLocalWorkloadPlaintextAndNonFileBackedTls() throws Exception {
    var request = WorldPublishedSpawnRequirementsGrpcCodecTest.evidence().request();
    startServer(pki.identity("world-server"), Mode.EXACT);

    assertThatThrownBy(() -> newClient(server, pki.identity("wrong-client")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("exact same-namespace Entity workload identity");

    var plaintext = pki.clientProperties(tempDirectory, pki.identity("entity-client"));
    plaintext.setPlaintext(true);
    assertThatThrownBy(() ->
            new WorldPublishedSpawnRequirementsClient(
                endpoints(server), plaintext, new GrpcChannelFactory(), NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("workload mTLS");

    var classpath = pki.clientProperties(tempDirectory, pki.identity("entity-client"));
    classpath.setCaCert("classpath:ca.crt");
    assertThatThrownBy(() ->
            new WorldPublishedSpawnRequirementsClient(
                endpoints(server), classpath, new GrpcChannelFactory(), NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file-backed");

    client = newClient(server, pki.identity("entity-client"));
    assertThatThrownBy(() -> client.read(request)).isInstanceOf(IllegalStateException.class);
    client.init();
    client.close();
    assertThatThrownBy(() -> client.read(request)).isInstanceOf(IllegalStateException.class);
    assertThat(headers).hasValue(0);
  }

  private enum Mode {
    EXACT,
    CHANGED_REQUEST,
    CHANGED_RELEASE,
    CHANGED_GRAPH,
    CHANGED_FAMILY,
    OVERSIZED
  }

  private void startServer(Identity identity, Mode mode) throws Exception {
    headers = new AtomicInteger();
    bodies = new AtomicInteger();
    var service =
        new WorldPublishedSpawnRequirementsReadServiceGrpc
            .WorldPublishedSpawnRequirementsReadServiceImplBase() {
          @Override
          public void readWorldPublishedSpawnRequirements(
              ReadWorldPublishedSpawnRequirementsRequest wire,
              StreamObserver<ReadWorldPublishedSpawnRequirementsResponse> observer) {
            bodies.incrementAndGet();
            assertThat(GrpcPeerIdentity.current().uri()).isEqualTo(ENTITY_URI);
            var request = WorldPublishedSpawnRequirementsGrpcCodec.fromRequest(wire);
            var evidence = WorldPublishedSpawnRequirementsGrpcCodecTest.evidence();
            var response = WorldPublishedSpawnRequirementsGrpcCodec.toResponse(request, evidence);
            if (mode == Mode.CHANGED_REQUEST) {
              response =
                  response.toBuilder()
                      .setRequest(
                          response.getRequest().toBuilder()
                              .setReadRequestId("ffffffff-ffff-4fff-8fff-ffffffffffff"))
                      .build();
            } else if (mode == Mode.CHANGED_RELEASE) {
              response =
                  response.toBuilder()
                      .setRequest(
                          response.getRequest().toBuilder()
                              .setExpectedReleaseAttestationDigest("sha256:" + "f".repeat(64)))
                      .build();
            } else if (mode == Mode.CHANGED_GRAPH) {
              response = response.toBuilder().setGraphDigest("sha256:" + "f".repeat(64)).build();
            } else if (mode == Mode.CHANGED_FAMILY) {
              response =
                  response.toBuilder()
                      .setFamilyCounts(
                          0,
                          response.getFamilyCounts(0).toBuilder()
                              .setFamily(
                                  net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType
                                      .WORLD_DESIGN_AGGREGATE_TYPE_UNSPECIFIED))
                      .build();
            } else if (mode == Mode.OVERSIZED) {
              response =
                  response.toBuilder()
                      .setGraphDigest(
                          "x"
                              .repeat(
                                  WorldPublishedSpawnRequirementsGrpcCodec.MAX_RESPONSE_WIRE_BYTES
                                      + 1))
                      .build();
            }
            observer.onNext(response);
            observer.onCompleted();
          }
        };
    ServerInterceptor countHeaders =
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call,
              Metadata metadata,
              ServerCallHandler<ReqT, RespT> next) {
            headers.incrementAndGet();
            return next.startCall(call, metadata);
          }
        };
    server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                    .trustManager(pki.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(
                ServerInterceptors.intercept(
                    service, countHeaders, new GrpcPeerIdentityInterceptor()))
            .build()
            .start();
  }

  private WorldPublishedSpawnRequirementsClient newClient(Server target, Identity local)
      throws Exception {
    return new WorldPublishedSpawnRequirementsClient(
        endpoints(target),
        pki.clientProperties(tempDirectory, local),
        new GrpcChannelFactory(),
        NAMESPACE);
  }

  private static ServiceEndpointsProperties endpoints(Server target) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService("localhost:" + target.getPort());
    return endpoints;
  }
}
