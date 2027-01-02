package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import java.net.ServerSocket;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationSettlementClient;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki;
import net.firedevops.firemud.worldmanagement.tenant.WorldFirstWalkInstallationRegistry.Registration;
import net.firedevops.firemud.worldmanagement.v1.AcquireCanonicalInitialAdmissionHoldRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchResponse;
import net.firedevops.firemud.worldmanagement.v1.FirstWalkInstallationState;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkIssuerCohortRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureStartRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldStartSessionExecutionTerminalRequest;
import net.firedevops.firemud.worldmanagement.v1.RegionMovesServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.RegisterFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.RevokeFirstWalkInstallationRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInitialAdmissionHoldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstanceLifecycleReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstallationOperatorServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkIssuerCohortReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldStartSessionExecutionTerminalReadServiceGrpc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.CannotCreateTransactionException;

/** Real loopback mTLS for the private first-walk listeners; World storage is mocked. */
class WorldFirstWalkListenersMtlsTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/playable-dev/sa/";
  private final WorldFirstWalkInstallationRegistry registry =
      mock(WorldFirstWalkInstallationRegistry.class);
  private final byte[] bytes = WorldFirstWalkInstallationFixture.bytes(root -> {});
  private final Registration registration =
      new Registration(5, WorldFirstWalkInstallationArtifact.parse(bytes), false);

  @Test
  void regionalMovesAllowOnlyTheExactWorkloadAndMethod() throws Exception {
    var pki = pki();
    var repository = mock(RegionMoveRepository.class);
    var look = mock(RegionMovesGrpcService.LookRoomHandler.class);
    var service = RegionMovesGrpcService.bind("playable-dev", repository, Optional.of(look));
    var server =
        OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
                true,
                "playable-dev",
                address(),
                OrdinaryDevAuthoringPrivateServerFactory.Purpose.WORLD_REGION_MOVES,
                keys(pki),
                pki.trustManagerFactory(),
                new LoggingInterceptor(
                    mock(net.firedevops.firemud.common.runtime.RuntimeIdentity.class)),
                new MetricsInterceptor(
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                new TracingInterceptor(
                    io.opentelemetry.api.OpenTelemetry.noop().getTracer("region-moves")),
                java.util.List.of(service))
            .start();
    try {
      var read = ReadMoveRoutesRequest.getDefaultInstance();
      var room = ReadLookRoomRequest.getDefaultInstance();
      var rooms = ReadLookRoomsRequest.getDefaultInstance();
      var send = ApplyMoveBatchRequest.getDefaultInstance();
      var settle = SettleRegionRequest.getDefaultInstance();
      var token = new Metadata();
      token.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer x");
      for (String denied : java.util.List.of("game-logic", "other-namespace", "account")) {
        assertThat(refusal(pki, denied, server, c -> moves(c).applyMoveBatch(send)))
            .isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refusal(pki, denied, server, c -> moves(c).settleRegion(settle)))
            .isEqualTo(Status.Code.PERMISSION_DENIED);
      }
      assertThat(refusal(pki, "game-session", server, c -> moves(c).readMoveRoutes(read)))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      assertThat(refusal(pki, "game-session", server, c -> moves(c).readLookRoom(room)))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      assertThat(refusal(pki, "game-session", server, c -> moves(c).readLookRooms(rooms)))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      for (String denied :
          java.util.List.of("account", "other-namespace", "other-namespace-logic")) {
        assertThat(refusal(pki, denied, server, c -> moves(c).readMoveRoutes(read)))
            .isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refusal(pki, denied, server, c -> moves(c).readLookRoom(room)))
            .isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(refusal(pki, denied, server, c -> moves(c).readLookRooms(rooms)))
            .isEqualTo(Status.Code.PERMISSION_DENIED);
      }
      assertThat(
              refusal(
                  pki,
                  "game-session",
                  server,
                  c ->
                      moves(c)
                          .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(token))
                          .applyMoveBatch(send)))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      verifyNoInteractions(repository, look);
      when(repository.routes(read)).thenReturn(ReadMoveRoutesResponse.getDefaultInstance());
      when(repository.apply(send.getBatch()))
          .thenReturn(ApplyMoveBatchResponse.getDefaultInstance());
      when(repository.settle(settle)).thenReturn(SettleRegionResponse.getDefaultInstance());
      when(look.read(room)).thenReturn(ReadLookRoomResponse.getDefaultInstance());
      when(look.readAll(rooms)).thenReturn(ReadLookRoomsResponse.getDefaultInstance());
      call(pki, "game-logic", server, c -> moves(c).readMoveRoutes(read));
      call(pki, "game-logic", server, c -> moves(c).readLookRoom(room));
      call(pki, "game-logic", server, c -> moves(c).readLookRooms(rooms));
      org.mockito.Mockito.verify(look).readAll(rooms);
      call(pki, "game-session", server, c -> moves(c).applyMoveBatch(send));
      call(pki, "game-session", server, c -> moves(c).settleRegion(settle));
      org.mockito.Mockito.verify(look).read(room);
      org.mockito.Mockito.verify(repository).routes(read);
      org.mockito.Mockito.verify(repository).apply(send.getBatch());
      org.mockito.Mockito.verify(repository).settle(settle);
      when(repository.routes(read)).thenThrow(new IllegalArgumentException("private request"));
      assertRegionalFailure(
          Status.Code.INVALID_ARGUMENT,
          () -> call(pki, "game-logic", server, c -> moves(c).readMoveRoutes(read)));
      when(repository.settle(settle))
          .thenThrow(Status.ABORTED.withDescription("private conflict").asRuntimeException());
      assertRegionalFailure(
          Status.Code.ABORTED,
          () -> call(pki, "game-session", server, c -> moves(c).settleRegion(settle)));
      when(repository.apply(any())).thenThrow(storageLost());
      var logger = (Logger) LoggerFactory.getLogger(RegionMovesGrpcService.class);
      var appender = new ListAppender<ILoggingEvent>();
      appender.start();
      logger.addAppender(appender);
      try {
        assertRegionalFailure(
            Status.Code.UNAVAILABLE,
            () -> call(pki, "game-session", server, c -> moves(c).applyMoveBatch(send)));
        doThrow(new IllegalStateException("private invariant")).when(repository).apply(any());
        assertRegionalFailure(
            Status.Code.INTERNAL,
            () -> call(pki, "game-session", server, c -> moves(c).applyMoveBatch(send)));
        doThrow(new org.springframework.transaction.TransactionSystemException("private commit"))
            .when(repository)
            .apply(any());
        assertRegionalFailure(
            Status.Code.UNAVAILABLE,
            () -> call(pki, "game-session", server, c -> moves(c).applyMoveBatch(send)));
        assertThat(appender.list)
            .anySatisfy(event ->
                assertThat(event.getFormattedMessage())
                    .contains("ApplyMoveBatch", "INTERNAL", "IllegalStateException"));
        assertThat(appender.list)
            .anySatisfy(event ->
                assertThat(event.getFormattedMessage())
                    .contains(
                        "ApplyMoveBatch",
                        "RegistryUnavailableException",
                        "CannotCreateTransactionException"));
        assertThat(appender.list)
            .allSatisfy(event -> {
              assertThat(event.getFormattedMessage())
                  .doesNotContain(
                      "storage", "connection lost", "private invariant", "private commit");
              assertThat(event.getThrowableProxy()).isNull();
            });
      } finally {
        logger.detachAppender(appender);
        appender.stop();
      }
    } finally {
      stop(server);
    }
  }

  private static RegionMovesServiceGrpc.RegionMovesServiceBlockingStub moves(
      ManagedChannel channel) {
    return RegionMovesServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
  }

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
      doThrow(storageLost()).when(registry).register(any());
      assertThat(
              refusal(
                  pki,
                  "operator",
                  server,
                  channel -> operator(channel).registerFirstWalkInstallation(register)))
          .isEqualTo(Status.Code.UNAVAILABLE);
    } finally {
      stop(server);
    }
  }

  private static RuntimeException storageLost() {
    return new WorldRuntimeInstallationRegistry.RegistryUnavailableException(
        "storage", new CannotCreateTransactionException("connection lost"));
  }

  @Test
  void onlyGameSessionReadsTheCurrentCohort() throws Exception {
    var pki = pki();
    when(registry.current()).thenReturn(registration);
    var lifecycle = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    String address = address();
    Server server = readServer(pki, "playable-dev", address, lifecycle).start();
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
      doThrow(storageLost()).when(registry).current();
      assertThat(
              refusal(
                  pki,
                  "game-session",
                  server,
                  channel -> cohort(channel).readCurrentFirstWalkIssuerCohort(request)))
          .isEqualTo(Status.Code.UNAVAILABLE);
      verifyNoInteractions(lifecycle);
    } finally {
      stop(server);
    }
  }

  private Server readServer(
      Pki pki,
      String namespace,
      String address,
      WorldCanonicalInstanceLifecycleReadRepository lifecycle)
      throws Exception {
    return WorldFirstWalkReadRpcRegistration.createUnstarted(
        true,
        namespace,
        address,
        keys(pki),
        pki.trustManagerFactory(),
        new LoggingInterceptor(mock(net.firedevops.firemud.common.runtime.RuntimeIdentity.class)),
        new MetricsInterceptor(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
        new TracingInterceptor(
            io.opentelemetry.api.OpenTelemetry.noop().getTracer("first-walk-test")),
        lifecycle,
        registry);
  }

  @Test
  void bothListenersRefusePublicAddressesAndOtherNamespaces() throws Exception {
    var pki = pki();
    var lifecycle = mock(WorldCanonicalInstanceLifecycleReadRepository.class);
    for (var binding :
        new String[][] {{"playable-dev", "0.0.0.0:6570"}, {"dev", "127.0.0.1:6570"}}) {
      assertThatThrownBy(() ->
              WorldFirstWalkInstallationOperatorRpcRegistration.createUnstarted(
                  true, binding[0], binding[1], keys(pki), pki.trustManagerFactory(), registry))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> readServer(pki, binding[0], binding[1], lifecycle))
          .isInstanceOf(IllegalArgumentException.class);
    }
    verifyNoInteractions(lifecycle);
    verifyNoInteractions(registry);
  }

  @Test
  void launchListenerServesOnlyItsOwnersAndRefusesOtherBindings() throws Exception {
    var pki = pki();
    var dsl = mock(org.jooq.DSLContext.class);
    Server server = launchServer(pki, true, "playable-dev", address(), dsl).start();
    try {
      // Preparation, activation and holds belong to Game Session; the terminals to Account.
      assertThat(
              refusal(
                  pki,
                  "account",
                  server,
                  channel ->
                      WorldCanonicalInitialAdmissionHoldServiceGrpc.newBlockingStub(channel)
                          .acquireCanonicalInitialAdmissionHold(
                              AcquireCanonicalInitialAdmissionHoldRequest.getDefaultInstance())))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      assertThat(
              refusal(
                  pki,
                  "game-session",
                  server,
                  channel ->
                      WorldStartSessionExecutionTerminalReadServiceGrpc.newBlockingStub(channel)
                          .readWorldStartSessionExecutionTerminal(
                              ReadWorldStartSessionExecutionTerminalRequest.getDefaultInstance())))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      assertThat(
              refusal(
                  pki,
                  "game-session",
                  server,
                  channel ->
                      WorldCanonicalInstanceLifecycleReadServiceGrpc.newBlockingStub(channel)
                          .readRunOwnedFixtureStartRoom(
                              ReadRunOwnedFixtureStartRoomRequest.getDefaultInstance())))
          .isEqualTo(Status.Code.UNIMPLEMENTED);
    } finally {
      stop(server);
    }
    assertThatThrownBy(() -> launchServer(pki, false, "playable-dev", address(), dsl))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> launchServer(pki, true, "dev", address(), dsl))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> launchServer(pki, true, "playable-dev", "0.0.0.0:6570", dsl))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(dsl);
  }

  private Server launchServer(
      Pki pki, boolean enabled, String namespace, String address, org.jooq.DSLContext dsl)
      throws Exception {
    return OrdinaryDevWorldLaunchRegistration.createUnstarted(
        enabled,
        namespace,
        address,
        keys(pki),
        pki.trustManagerFactory(),
        new LoggingInterceptor(mock(net.firedevops.firemud.common.runtime.RuntimeIdentity.class)),
        new MetricsInterceptor(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
        new TracingInterceptor(
            io.opentelemetry.api.OpenTelemetry.noop().getTracer("first-walk-test")),
        dsl,
        mock(org.springframework.transaction.PlatformTransactionManager.class),
        java.time.Duration.ofSeconds(2),
        mock(WorldCanonicalFrozenTopologyRepository.class),
        registry,
        WorldAuthoredRuntimeManualFactoryTest.clients(),
        mock(AccountStartSessionWorldParticipationSettlementClient.class),
        mock(AccountStartSessionActivationProtectionSettlementClient.class));
  }

  private static Pki pki() throws Exception {
    return LoopbackMtlsTestPki.createInProcess(
        "first-walk-test-ca",
        new IdentitySpec("world", WORKLOAD + "world-management-service", true),
        new IdentitySpec("operator", WORKLOAD + "playable-dev-installation-operator", false),
        new IdentitySpec("game-session", WORKLOAD + "game-session-service", false),
        new IdentitySpec("game-logic", WORKLOAD + "game-logic-service", false),
        new IdentitySpec("account", WORKLOAD + "account-service", false),
        new IdentitySpec(
            "other-namespace", "spiffe://firemud/ns/dev/sa/game-session-service", false),
        new IdentitySpec(
            "other-namespace-logic", "spiffe://firemud/ns/dev/sa/game-logic-service", false),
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

  private static void assertRegionalFailure(Status.Code expected, Executable call)
      throws Exception {
    var failure = assertThrows(StatusRuntimeException.class, call);
    assertThat(failure.getStatus().getCode()).isEqualTo(expected);
    var status = StatusProto.fromThrowable(failure);
    assertThat(status).isNotNull();
    assertThat(status.getMessage()).isEqualTo("World regional request failed");
    assertThat(status.getDetailsCount()).isOne();
    assertThat(status.getDetails(0).unpack(ErrorDetail.class))
        .isEqualTo(
            ErrorDetail.newBuilder()
                .setCode(expected.name())
                .setMessage(status.getMessage())
                .build());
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
