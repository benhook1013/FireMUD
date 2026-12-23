package net.firedevops.firemud.gamedesign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.UnknownFieldSet;
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateGrpcCodec;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReceipt;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldVersionStateServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GetAuthoredWorldVersionStateRequest;
import net.firedevops.firemud.gamedesign.v1.GetAuthoredWorldVersionStateResponse;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Identity;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.TlsTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Physical socket proof for the source-qualified current version-state read boundary.
 *
 * <p>Received from donor PR #2964 (fce63ebd), adapted to the standalone version-state service and
 * current canonical Version identity. No production registration is added.
 *
 * <p>The production peer extractor, standalone gRPC handler, and shared client run over ephemeral
 * mTLS sockets. The version-state producer is mocked and returns a complete digest-valid receipt;
 * this suite does not prove the producer's owner snapshot, database state, World mutation, or
 * publication fence.
 */
class AuthoredWorldVersionStateMtlsTest {
  private static final String NAMESPACE = "test";
  private static final String METHOD =
      "gamedesign.v1.AuthoredWorldVersionStateService/GetAuthoredWorldVersionState";
  private static final UUID REGISTRATION_REQUEST_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID SOURCE_OPERATION_ID =
      UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID TENANT_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final UUID READ_REQUEST_ID =
      UUID.fromString("44444444-4444-4444-8444-444444444444");
  private static final AuthoredWorldSourceEvidence SOURCE_EVIDENCE = sourceEvidence();
  private static final AuthoredWorldVersionStateEvidence.Request READ_REQUEST =
      new AuthoredWorldVersionStateEvidence.Request(
          1,
          NAMESPACE,
          READ_REQUEST_ID,
          TENANT_ID,
          "harbor-world",
          SOURCE_OPERATION_ID,
          SOURCE_EVIDENCE.evidenceDigest(),
          17L);
  private static final AuthoredWorldVersionStateEvidence VERSION_STATE_EVIDENCE =
      AuthoredWorldVersionStateEvidence.create(
          READ_REQUEST,
          SOURCE_EVIDENCE,
          UUID.fromString("66666666-6666-4666-8666-666666666666"),
          VersionLifecycleState.VERSION_LIFECYCLE_STATE_DRAFT,
          9L);
  private static LoopbackMtlsTestPki.Pki pki;

  private AuthoredWorldVersionStateService versionStateService;
  private Server server;
  private AtomicReference<ResponseMutation> responseMutation;

  @BeforeAll
  static void generateEphemeralPki() throws Exception {
    pki =
        LoopbackMtlsTestPki.createInProcess(
            "Authored Version State Test CA",
            new IdentitySpec(
                "game-design-service", "spiffe://firemud/ns/test/sa/game-design-service", true),
            new IdentitySpec(
                "wrong-game-design-server-workload",
                "spiffe://firemud/ns/test/sa/world-management-service",
                true),
            new IdentitySpec(
                "wrong-game-design-server-namespace",
                "spiffe://firemud/ns/other-test/sa/game-design-service",
                true),
            new IdentitySpec(
                "world-management-service",
                "spiffe://firemud/ns/test/sa/world-management-service",
                false),
            new IdentitySpec(
                "game-session-service", "spiffe://firemud/ns/test/sa/game-session-service", false),
            new IdentitySpec(
                "wrong-namespace-world-management-service",
                "spiffe://firemud/ns/other-test/sa/world-management-service",
                false),
            IdentitySpec.withoutWorkloadUri("trusted-certificate-without-workload-uri", false));
  }

  @BeforeEach
  void startPhysicalReceiver() throws Exception {
    versionStateService = mock(AuthoredWorldVersionStateService.class);
    when(versionStateService.read(READ_REQUEST)).thenReturn(VERSION_STATE_EVIDENCE);
    responseMutation = new AtomicReference<>(ResponseMutation.NONE);
    server = startReceiver(pki.identity("game-design-service"));
  }

  @AfterEach
  void stopPhysicalReceiver() throws Exception {
    if (server != null) {
      stopServer(server);
      server = null;
    }
  }

  @Test
  void exactSameNamespaceWorldWorkloadReceivesCompleteVersionStateEvidenceOverSocket(
      @TempDir Path directory) throws Exception {
    AuthoredWorldVersionStateClient client =
        newSharedClient(directory, server, pki.identity("world-management-service"));
    try {
      client.init();

      assertThat(client.read(READ_REQUEST)).isEqualTo(VERSION_STATE_EVIDENCE);
    } finally {
      client.close();
    }

    verify(versionStateService).read(READ_REQUEST);
  }

  @Test
  void wrongServiceNamespaceAndSharedCertificatesAreRejectedBeforeProducerRead() throws Exception {
    for (Identity clientCertificate :
        List.of(
            pki.identity("game-session-service"),
            pki.identity("wrong-namespace-world-management-service"),
            pki.identity("trusted-certificate-without-workload-uri"))) {
      ManagedChannel channel = channel(server, clientCertificate);
      try {
        assertStatus(
            () -> versionStateStub(channel).getAuthoredWorldVersionState(wireReadRequest()),
            Status.Code.PERMISSION_DENIED);
      } finally {
        stopChannel(channel);
      }
    }

    verifyNoInteractions(versionStateService);
  }

  @Test
  void missingClientCertificateCannotSupplyAnAuthenticatedPeerToProducer() throws Exception {
    ManagedChannel channel = channel(server, null);
    try {
      assertTlsDenied(
          () -> versionStateStub(channel).getAuthoredWorldVersionState(wireReadRequest()), METHOD);
    } finally {
      stopChannel(channel);
    }

    verifyNoInteractions(versionStateService);
  }

  @Test
  void unknownClosedRequestFieldsAreRejectedBeforeProducerRead() throws Exception {
    ManagedChannel channel = channel(server, pki.identity("world-management-service"));
    GetAuthoredWorldVersionStateRequest unknownFieldRequest =
        wireReadRequest().toBuilder()
            .setUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                    .build())
            .build();
    try {
      assertStatus(
          () -> versionStateStub(channel).getAuthoredWorldVersionState(unknownFieldRequest),
          Status.Code.INVALID_ARGUMENT);
    } finally {
      stopChannel(channel);
    }

    verifyNoInteractions(versionStateService);
  }

  @Test
  void worldClientRejectsWrongSameCaServerIdentityBeforeSendingAnyRpc(@TempDir Path directory)
      throws Exception {
    for (Identity serverCertificate :
        List.of(
            pki.identity("wrong-game-design-server-workload"),
            pki.identity("wrong-game-design-server-namespace"))) {
      InboundRpcCapture inboundRpcCapture = new InboundRpcCapture();
      Server wrongIdentityServer = startReceiver(serverCertificate, inboundRpcCapture);
      AuthoredWorldVersionStateClient client =
          newSharedClient(
              directory.resolve(UUID.randomUUID().toString()),
              wrongIdentityServer,
              pki.identity("world-management-service"));
      try {
        client.init();
        assertServerPeerRefused(() -> client.read(READ_REQUEST));
        inboundRpcCapture.assertNoInboundRequests();
      } finally {
        client.close();
        stopServer(wrongIdentityServer);
      }
    }

    verifyNoInteractions(versionStateService);
  }

  @Test
  void worldClientRejectsMismatchedCompleteEvidenceOverPhysicalSocket(@TempDir Path directory)
      throws Exception {
    AuthoredWorldVersionStateClient client =
        newSharedClient(directory, server, pki.identity("world-management-service"));
    try {
      client.init();

      responseMutation.set(ResponseMutation.CHANGE_READ_REQUEST_ID);
      assertClientCodecRejected(
          () -> client.read(READ_REQUEST), "does not echo the exact read request");

      responseMutation.set(ResponseMutation.CHANGE_SOURCE_DISPLAY_NAME);
      assertClientCodecRejected(
          () -> client.read(READ_REQUEST), "Request digest does not match the registration tuple");

      responseMutation.set(ResponseMutation.CHANGE_SOURCE_OPERATION_ID_WITH_VALID_DIGEST);
      assertClientCodecRejected(
          () -> client.read(READ_REQUEST), "does not match the exact version-state request");

      responseMutation.set(ResponseMutation.CHANGE_VERSION_STATE_EPOCH);
      assertClientCodecRejected(
          () -> client.read(READ_REQUEST),
          "evidence digest does not match the exact current-state tuple");

      responseMutation.set(ResponseMutation.ADD_UNKNOWN_SOURCE_FIELD);
      assertClientCodecRejected(
          () -> client.read(READ_REQUEST),
          "AuthoredWorldSourceReceipt contains unsupported fields");
    } finally {
      client.close();
    }

    verify(versionStateService, times(5)).read(READ_REQUEST);
  }

  private Server startReceiver(Identity serverCertificate) throws Exception {
    return startReceiver(serverCertificate, null);
  }

  private Server startReceiver(Identity serverCertificate, InboundRpcCapture inboundRpcCapture)
      throws Exception {
    AuthoredWorldVersionStateGrpcService service =
        new AuthoredWorldVersionStateGrpcService(versionStateService, NAMESPACE);
    ServerInterceptor[] interceptors =
        inboundRpcCapture == null
            ? new ServerInterceptor[] {
              responseMutationInterceptor(responseMutation), new GrpcPeerIdentityInterceptor()
            }
            : new ServerInterceptor[] {
              inboundRpcCapture,
              responseMutationInterceptor(responseMutation),
              new GrpcPeerIdentityInterceptor()
            };
    return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
        .sslContext(
            GrpcSslContexts.configure(
                    SslContextBuilder.forServer(
                        serverCertificate.privateKey(), serverCertificate.certificate()))
                .trustManager(pki.caCertificate())
                .clientAuth(ClientAuth.REQUIRE)
                .build())
        .addService(ServerInterceptors.intercept(service, interceptors))
        .build()
        .start();
  }

  private AuthoredWorldVersionStateClient newSharedClient(
      Path directory, Server receiver, Identity clientCertificate) throws Exception {
    Files.createDirectories(directory);
    CommonGrpcClientProperties tls = pki.clientProperties(directory, clientCertificate);
    ServiceEndpointsProperties endpoints = new ServiceEndpointsProperties();
    endpoints.setGameDesignService("localhost:" + receiver.getPort());
    return new AuthoredWorldVersionStateClient(endpoints, tls, new GrpcChannelFactory(), NAMESPACE);
  }

  private ManagedChannel channel(Server receiver, Identity clientCertificate) throws Exception {
    var sslContextBuilder = GrpcSslContexts.forClient().trustManager(pki.caCertificate());
    if (clientCertificate != null) {
      sslContextBuilder.keyManager(clientCertificate.privateKey(), clientCertificate.certificate());
    }
    return NettyChannelBuilder.forAddress(new InetSocketAddress("127.0.0.1", receiver.getPort()))
        .sslContext(sslContextBuilder.build())
        .build();
  }

  private static AuthoredWorldVersionStateServiceGrpc.AuthoredWorldVersionStateServiceBlockingStub
      versionStateStub(ManagedChannel channel) {
    return AuthoredWorldVersionStateServiceGrpc.newBlockingStub(channel)
        .withDeadlineAfter(3, TimeUnit.SECONDS);
  }

  private static GetAuthoredWorldVersionStateRequest wireReadRequest() {
    return AuthoredWorldVersionStateGrpcCodec.toRequest(READ_REQUEST);
  }

  private static ServerInterceptor responseMutationInterceptor(
      AtomicReference<ResponseMutation> pendingMutation) {
    return new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        ServerCall<ReqT, RespT> forwardingCall =
            new SimpleForwardingServerCall<>(call) {
              @Override
              public void sendMessage(RespT message) {
                super.sendMessage(
                    mutateResponse(message, pendingMutation.getAndSet(ResponseMutation.NONE)));
              }
            };
        return next.startCall(forwardingCall, headers);
      }
    };
  }

  @SuppressWarnings("unchecked")
  private static <Response> Response mutateResponse(Response response, ResponseMutation mutation) {
    if (mutation == ResponseMutation.NONE) {
      return response;
    }
    if (!(response instanceof GetAuthoredWorldVersionStateResponse versionStateResponse)) {
      throw new IllegalStateException(
          "Response mutation does not match the version-state read RPC");
    }
    var evidence = versionStateResponse.getEvidence();
    return (Response)
        switch (mutation) {
          case CHANGE_READ_REQUEST_ID ->
              versionStateResponse.toBuilder()
                  .setEvidence(
                      evidence.toBuilder().setReadRequestId("55555555-5555-4555-8555-555555555555"))
                  .build();
          case CHANGE_SOURCE_DISPLAY_NAME ->
              versionStateResponse.toBuilder()
                  .setEvidence(
                      evidence.toBuilder()
                          .setSourceEvidence(
                              evidence.getSourceEvidence().toBuilder()
                                  .setWorldDisplayName("Changed display name")))
                  .build();
          case CHANGE_SOURCE_OPERATION_ID_WITH_VALID_DIGEST ->
              versionStateResponse.toBuilder()
                  .setEvidence(
                      evidence.toBuilder()
                          .setSourceEvidence(
                              sourceReceiptWithChangedOperationId(evidence.getSourceEvidence())))
                  .build();
          case CHANGE_VERSION_STATE_EPOCH ->
              versionStateResponse.toBuilder()
                  .setEvidence(evidence.toBuilder().setVersionStateEpoch(10L))
                  .build();
          case ADD_UNKNOWN_SOURCE_FIELD ->
              versionStateResponse.toBuilder()
                  .setEvidence(
                      evidence.toBuilder()
                          .setSourceEvidence(
                              evidence.getSourceEvidence().toBuilder()
                                  .setUnknownFields(
                                      UnknownFieldSet.newBuilder()
                                          .addField(
                                              99,
                                              UnknownFieldSet.Field.newBuilder()
                                                  .addVarint(1)
                                                  .build())
                                          .build())))
                  .build();
          case NONE -> versionStateResponse;
        };
  }

  private static void assertStatus(Runnable call, Status.Code expectedCode) {
    Throwable failure = catchFailure(call);
    assertThat(failure)
        .as("RPC should fail with %s: %s", expectedCode, diagnostics(failure))
        .isInstanceOf(StatusRuntimeException.class);
    assertThat(Status.fromThrowable(failure).getCode())
        .as("RPC denial evidence: %s", diagnostics(failure))
        .isEqualTo(expectedCode);
  }

  private static AuthoredWorldSourceReceipt sourceReceiptWithChangedOperationId(
      AuthoredWorldSourceReceipt sourceReceipt) {
    UUID changedOperationId = UUID.fromString("55555555-5555-4555-8555-555555555555");
    String changedEvidenceDigest =
        AuthoredWorldSourceDigest.evidenceDigest(
            sourceReceipt.getTargetNamespace(),
            UUID.fromString(sourceReceipt.getRegistrationRequestId()),
            changedOperationId,
            sourceReceipt.getRequestDigest(),
            UUID.fromString(sourceReceipt.getCanonicalTenantId()),
            sourceReceipt.getTenantSlug(),
            sourceReceipt.getWorldSlug(),
            sourceReceipt.getWorldDisplayName(),
            sourceReceipt.getSourceGameRowId(),
            sourceReceipt.getSourceGameTenantKey(),
            sourceReceipt.getProvenanceKind());
    return sourceReceipt.toBuilder()
        .setOperationId(changedOperationId.toString())
        .setEvidenceDigest(changedEvidenceDigest)
        .build();
  }

  private static void assertServerPeerRefused(Runnable call) {
    Throwable failure = catchFailure(call);
    assertThat(failure).isInstanceOf(StatusRuntimeException.class);
    assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(Status.fromThrowable(failure).getDescription())
        .contains("exact authenticated server workload identity");
  }

  private static void assertClientCodecRejected(Runnable call, String expectedEvidence) {
    Throwable failure = catchFailure(call);
    assertThat(failure).isInstanceOf(IllegalStateException.class);
    assertThat(diagnostics(failure)).contains(expectedEvidence);
  }

  private static void assertTlsDenied(Runnable call, String method) {
    Throwable failure = catchFailure(call);
    assertThat(failure)
        .as(
            "%s must fail with client-certificate handshake evidence: %s",
            method, diagnostics(failure))
        .isInstanceOf(StatusRuntimeException.class);
    assertThat(Status.fromThrowable(failure).getCode())
        .as(
            "%s must fail at TLS rather than by application timeout: %s",
            method, diagnostics(failure))
        .isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(TlsTestSupport.isTlsHandshakeRejection(failure))
        .as(
            "%s cause chain must identify client-certificate rejection: %s",
            method, diagnostics(failure))
        .isTrue();
  }

  private static AuthoredWorldSourceEvidence sourceEvidence() {
    String tenantSlug = "firemud";
    String worldSlug = "harbor-world";
    String worldDisplayName = "Harbor World";
    String sourceGameTenantKey = "legacy-game-17";
    String provenanceKind = "NEW_GAME_ROW";
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            NAMESPACE, REGISTRATION_REQUEST_ID, TENANT_ID, tenantSlug, worldSlug, worldDisplayName);
    String evidenceDigest =
        AuthoredWorldSourceDigest.evidenceDigest(
            NAMESPACE,
            REGISTRATION_REQUEST_ID,
            SOURCE_OPERATION_ID,
            requestDigest,
            TENANT_ID,
            tenantSlug,
            worldSlug,
            worldDisplayName,
            17L,
            sourceGameTenantKey,
            provenanceKind);
    return new AuthoredWorldSourceEvidence(
        1,
        NAMESPACE,
        REGISTRATION_REQUEST_ID,
        SOURCE_OPERATION_ID,
        requestDigest,
        TENANT_ID,
        tenantSlug,
        worldSlug,
        worldDisplayName,
        17L,
        sourceGameTenantKey,
        provenanceKind,
        evidenceDigest);
  }

  private static void stopServer(Server server) throws InterruptedException {
    server.shutdownNow();
    assertThat(server.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
  }

  private static void stopChannel(ManagedChannel channel) throws InterruptedException {
    channel.shutdownNow();
    assertThat(channel.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
  }

  private static Throwable catchFailure(Runnable action) {
    try {
      action.run();
      return null;
    } catch (Throwable throwable) {
      return throwable;
    }
  }

  private static String diagnostics(Throwable throwable) {
    if (throwable == null) {
      return "RPC unexpectedly completed";
    }
    StringBuilder result = new StringBuilder();
    for (Throwable current = throwable; current != null; current = current.getCause()) {
      if (!result.isEmpty()) {
        result.append(" <- ");
      }
      result.append(current.getClass().getName()).append(": ").append(current.getMessage());
    }
    return result.toString();
  }

  private static final class InboundRpcCapture implements ServerInterceptor {
    private final AtomicInteger rpcCount = new AtomicInteger();
    private final AtomicInteger metadataCount = new AtomicInteger();
    private final AtomicInteger requestMessageCount = new AtomicInteger();
    private final AtomicReference<String> methodName = new AtomicReference<>();
    private final AtomicReference<Metadata> requestMetadata = new AtomicReference<>();

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      rpcCount.incrementAndGet();
      metadataCount.incrementAndGet();
      methodName.set(call.getMethodDescriptor().getFullMethodName());
      requestMetadata.set(headers);
      ServerCall.Listener<ReqT> listener = next.startCall(call, headers);
      return new SimpleForwardingServerCallListener<>(listener) {
        @Override
        public void onMessage(ReqT message) {
          requestMessageCount.incrementAndGet();
          super.onMessage(message);
        }
      };
    }

    private void assertNoInboundRequests() {
      assertThat(rpcCount.get()).isZero();
      assertThat(metadataCount.get()).isZero();
      assertThat(requestMessageCount.get()).isZero();
      assertThat(methodName.get()).isNull();
      assertThat(requestMetadata.get()).isNull();
    }
  }

  private enum ResponseMutation {
    NONE,
    CHANGE_READ_REQUEST_ID,
    CHANGE_SOURCE_DISPLAY_NAME,
    CHANGE_SOURCE_OPERATION_ID_WITH_VALID_DIGEST,
    CHANGE_VERSION_STATE_EPOCH,
    ADD_UNKNOWN_SOURCE_FIELD
  }
}
