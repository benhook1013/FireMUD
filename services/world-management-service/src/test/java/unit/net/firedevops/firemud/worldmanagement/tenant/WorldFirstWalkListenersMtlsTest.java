package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import java.net.ServerSocket;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki;
import net.firedevops.firemud.worldmanagement.tenant.WorldFirstWalkInstallationRegistry.Registration;
import net.firedevops.firemud.worldmanagement.v1.FirstWalkInstallationState;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkIssuerCohortRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.RegisterFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.RevokeFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstallationOperatorServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkIssuerCohortReadServiceGrpc;
import org.junit.jupiter.api.Test;

/** Real loopback mTLS for the two first-walk listeners; World storage is mocked. */
class WorldFirstWalkListenersMtlsTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/playable-dev/sa/";
  private final WorldFirstWalkInstallationRegistry registry =
      mock(WorldFirstWalkInstallationRegistry.class);
  private final byte[] bytes = WorldFirstWalkInstallationFixture.bytes(root -> {});
  private final Registration registration =
      new Registration(5, WorldFirstWalkInstallationArtifact.parse(bytes), false);

  @Test
  void onlyTheDedicatedOperatorCertificateRegistersRevokesAndReads() throws Exception {
    var pki = pki();
    when(registry.register(any())).thenReturn(registration);
    when(registry.readLatest()).thenReturn(Optional.empty());
    when(registry.revoke(5, registration.identity().digest()))
        .thenReturn(new Registration(5, registration.artifact(), true));
    String address = address();
    Server server =
        WorldFirstWalkInstallationOperatorRpcRegistration.createUnstarted(
                true, "playable-dev", address, keys(pki), pki.trustManagerFactory(), registry)
            .start();
    try {
      var register =
          RegisterFirstWalkInstallationRequest.newBuilder()
              .setCanonicalArtifactBytes(ByteString.copyFrom(bytes))
              .build();
      for (String denied : new String[] {"game-session", "unnamed"}) {
        assertThat(
                refusal(
                    pki,
                    denied,
                    server,
                    channel -> operator(channel).registerFirstWalkInstallation(register)))
            .isEqualTo(Status.Code.PERMISSION_DENIED);
      }
      var token = new Metadata();
      token.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer x");
      assertThat(
              refusal(
                  pki,
                  "operator",
                  server,
                  channel ->
                      operator(channel)
                          .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(token))
                          .registerFirstWalkInstallation(register)))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      verifyNoInteractions(registry);

      var state =
          call(
              pki,
              "operator",
              server,
              channel -> operator(channel).registerFirstWalkInstallation(register));
      assertThat(state.getPresent()).isTrue();
      assertThat(state.getRevoked()).isFalse();
      assertThat(state.getCanonicalArtifactBytes().toByteArray()).isEqualTo(bytes);
      assertThat(FirstWalkInstanceSourceCodec.fromWire(state.getRegistration()))
          .isEqualTo(registration.identity());
      assertThat(
              call(
                      pki,
                      "operator",
                      server,
                      channel ->
                          operator(channel)
                              .revokeFirstWalkInstallation(
                                  RevokeFirstWalkInstallationRequest.newBuilder()
                                      .setRevision(5)
                                      .setArtifactDigest(registration.identity().digest())
                                      .build()))
                  .getRevoked())
          .isTrue();
      FirstWalkInstallationState empty =
          call(
              pki,
              "operator",
              server,
              channel ->
                  operator(channel)
                      .readFirstWalkInstallation(
                          ReadFirstWalkInstallationRequest.getDefaultInstance()));
      assertThat(empty).isEqualTo(FirstWalkInstallationState.getDefaultInstance());

      when(registry.register(any()))
          .thenThrow(new WorldRuntimeInstallationRegistry.RegistryUnavailableException("current"));
      assertThat(
              refusal(
                  pki,
                  "operator",
                  server,
                  channel -> operator(channel).registerFirstWalkInstallation(register)))
          .isEqualTo(Status.Code.FAILED_PRECONDITION);
    } finally {
      stop(server);
    }
  }

  @Test
  void onlyGameSessionReadsTheCurrentCohort() throws Exception {
    var pki = pki();
    when(registry.current()).thenReturn(registration);
    var lifecycle = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    String address = address();
    Server server =
        WorldFirstWalkReadRpcRegistration.createUnstarted(
                true,
                "playable-dev",
                address,
                keys(pki),
                pki.trustManagerFactory(),
                new LoggingInterceptor(
                    mock(net.firedevops.firemud.common.runtime.RuntimeIdentity.class)),
                new MetricsInterceptor(
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                new TracingInterceptor(
                    io.opentelemetry.api.OpenTelemetry.noop().getTracer("first-walk-test")),
                lifecycle,
                registry)
            .start();
    try {
      var request =
          ReadCurrentFirstWalkIssuerCohortRequest.newBuilder()
              .setCorrelationId(UUID.randomUUID().toString())
              .build();
      for (String denied : new String[] {"account", "other-namespace", "operator"}) {
        assertThat(
                refusal(
                    pki,
                    denied,
                    server,
                    channel -> cohort(channel).readCurrentFirstWalkIssuerCohort(request)))
            .as(denied)
            .isIn(Status.Code.PERMISSION_DENIED, Status.Code.UNAUTHENTICATED);
      }
      verifyNoInteractions(registry);
      var response =
          call(
              pki,
              "game-session",
              server,
              channel -> cohort(channel).readCurrentFirstWalkIssuerCohort(request));
      assertThat(response.getCanonicalCohortBytes().toByteArray())
          .isEqualTo(registration.artifact().cohortBytes());
      var stale =
          request.toBuilder()
              .setExpectedRegistration(
                  FirstWalkInstanceSourceCodec.toWire(registration.artifact().identity(4)))
              .build();
      assertThat(
              refusal(
                  pki,
                  "game-session",
                  server,
                  channel -> cohort(channel).readCurrentFirstWalkIssuerCohort(stale)))
          .isEqualTo(Status.Code.FAILED_PRECONDITION);
      verifyNoInteractions(lifecycle);
    } finally {
      stop(server);
    }
  }

  @Test
  void bothListenersRefusePublicAddressesAndOtherNamespaces() throws Exception {
    var pki = pki();
    for (var binding :
        new String[][] {{"playable-dev", "0.0.0.0:6570"}, {"dev", "127.0.0.1:6570"}}) {
      assertThatThrownBy(() ->
              WorldFirstWalkInstallationOperatorRpcRegistration.createUnstarted(
                  true, binding[0], binding[1], keys(pki), pki.trustManagerFactory(), registry))
          .isInstanceOf(IllegalArgumentException.class);
    }
    verifyNoInteractions(registry);
  }

  private static Pki pki() throws Exception {
    return LoopbackMtlsTestPki.createInProcess(
        "first-walk-test-ca",
        new IdentitySpec("world", WORKLOAD + "world-management-service", true),
        new IdentitySpec("operator", WORKLOAD + "playable-dev-installation-operator", false),
        new IdentitySpec("game-session", WORKLOAD + "game-session-service", false),
        new IdentitySpec("account", WORKLOAD + "account-service", false),
        new IdentitySpec(
            "other-namespace", "spiffe://firemud/ns/dev/sa/game-session-service", false),
        new IdentitySpec("unnamed", null, false));
  }

  private static KeyManagerFactory keys(Pki pki) throws Exception {
    return pki.keyManagerFactory(pki.identity("world"));
  }

  private static String address() throws Exception {
    try (var socket = new ServerSocket(0)) {
      return "127.0.0.1:" + socket.getLocalPort();
    }
  }

  private static WorldFirstWalkInstallationOperatorServiceGrpc
          .WorldFirstWalkInstallationOperatorServiceBlockingStub
      operator(ManagedChannel channel) {
    return WorldFirstWalkInstallationOperatorServiceGrpc.newBlockingStub(channel)
        .withDeadlineAfter(10, TimeUnit.SECONDS);
  }

  private static WorldFirstWalkIssuerCohortReadServiceGrpc
          .WorldFirstWalkIssuerCohortReadServiceBlockingStub
      cohort(ManagedChannel channel) {
    return WorldFirstWalkIssuerCohortReadServiceGrpc.newBlockingStub(channel)
        .withDeadlineAfter(10, TimeUnit.SECONDS);
  }

  private static Status.Code refusal(
      Pki pki, String alias, Server server, Function<ManagedChannel, ?> operation)
      throws Exception {
    try {
      call(pki, alias, server, operation);
    } catch (io.grpc.StatusRuntimeException refused) {
      return refused.getStatus().getCode();
    }
    throw new AssertionError(alias + " was accepted");
  }

  private static <T> T call(
      Pki pki, String alias, Server server, Function<ManagedChannel, T> operation)
      throws Exception {
    var identity = pki.identity(alias);
    var channel =
        NettyChannelBuilder.forAddress("localhost", server.getPort())
            .sslContext(
                GrpcSslContexts.forClient()
                    .trustManager(pki.caCertificate())
                    .keyManager(identity.privateKey(), identity.certificate())
                    .build())
            .build();
    try {
      return operation.apply(channel);
    } finally {
      channel.shutdownNow();
      channel.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void stop(Server server) throws InterruptedException {
    server.shutdownNow();
    assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
  }
}
