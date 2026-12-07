package net.firedevops.firemud.gamesession.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ConnectivityState;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.EquivalentAddressGroup;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.NameResolver;
import io.grpc.NameResolverProvider;
import io.grpc.NameResolverRegistry;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerStreamTracer;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.account.v1.AccountServiceGrpc;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionRequest;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionResponse;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

/** Real loopback mTLS with a controlled Account result; not Account sources or final admission. */
@Timeout(90)
class AccountTenantCapacityClientMtlsTest {
  private static final String TLS_RELOAD_PROPERTY = "firemud.grpc.tls-reload.enabled";
  private static final UUID ACCOUNT_RESERVATION_ID =
      UUID.fromString("a0577a29-9be2-42a0-9770-4c2a90581358");
  @TempDir static Path directory;
  private static LoopbackMtlsTestPki.Pki pki;

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        " \t ",
        "account.internal",
        "dns:///account.internal",
        "dns:///account.internal/extra:7443",
        "dns:///account.internal%2Fextra:7443",
        "dns:///account.internal:7443?alternate=1",
        "dns://resolver.internal/account.internal:7443",
        "account.internal:7443/path://ignored",
        "test:///account",
        "capacity-retry-test:/account",
        "account.internal:0",
        "account.internal:65536"
      })
  void initializationRequiresAnExplicitPrivateTarget(String target) throws Exception {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(target);
    var factory = mock(GrpcChannelFactory.class);
    try (var client =
        new AccountTenantCapacityClient(
            endpoints,
            pki.clientProperties(directory, pki.identity("client")),
            factory,
            "prod",
            Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC))) {
      assertThatThrownBy(client::init)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Explicit private Account capacity target is required");
      verifyNoInteractions(factory);
    }
  }

  @BeforeAll
  static void certificates() throws Exception {
    pki =
        LoopbackMtlsTestPki.create(
            directory,
            "Capacity client test CA",
            new LoopbackMtlsTestPki.IdentitySpec(
                "client", "spiffe://firemud/ns/prod/sa/game-session-service", false),
            new LoopbackMtlsTestPki.IdentitySpec(
                "account", "spiffe://firemud/ns/prod/sa/account-service", true),
            new LoopbackMtlsTestPki.IdentitySpec(
                "wrong", "spiffe://firemud/ns/prod/sa/world-management-service", true));
  }

  @ParameterizedTest
  @CsvSource({
    "account.internal:7443, dns:///account.internal:7443",
    "dns:7443, dns:///dns:7443",
    "dns:///account.internal:7443, dns:///account.internal:7443",
    "DNS:///account.internal:7443, dns:///account.internal:7443",
    "dns:/account.internal:7443, dns:///account.internal:7443",
    "[::1]:7443, dns:///%5B::1%5D:7443"
  })
  void channelFactoryReceivesValidatedAccountEndpoint(String configured, String target)
      throws Exception {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(configured);
    var factory = mock(GrpcChannelFactory.class);
    when(factory.buildChannelWithoutRetries(eq(target), anyInt(), any(), anyBoolean()))
        .thenReturn(mock(ManagedChannel.class));
    try (var client =
        new AccountTenantCapacityClient(
            endpoints,
            pki.clientProperties(directory, pki.identity("client")),
            factory,
            "prod",
            Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC))) {
      client.init();
      verify(factory).buildChannelWithoutRetries(eq(target), anyInt(), any(), anyBoolean());
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "[::1]:7443",
        "dns:///%5B::1%5D:7443",
        "dns:///account.internal:7443",
        "DNS:///account.internal:7443"
      })
  void resolverEndpointBuildsARealNettyChannel(String target) throws Exception {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(target);
    try (var client =
        new AccountTenantCapacityClient(
            endpoints,
            pki.clientProperties(directory, pki.identity("client")),
            new GrpcChannelFactory(),
            "prod",
            Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC))) {
      client.init();
    }
  }

  @Test
  void exactAccountPeerReceivesCompleteRequestAndExactRetryKeepsReservation() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicInteger messages = new AtomicInteger();
    AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    Server server =
        server(
            "account",
            calls,
            false,
            new AtomicLong(),
            new AtomicBoolean(true),
            serverFailure,
            null,
            messages);
    try (AutoCloseable stopServer = () -> stop(server);
        var client = client(server)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest();
      var first = client.commit(request, deadline());
      var replay = client.commit(request, deadline());
      assertThat(first.reservationId()).isEqualTo(ACCOUNT_RESERVATION_ID);
      assertThat(replay).isEqualTo(first);
      assertThat(first.identity()).isEqualTo(request.identity());
      assertThat(serverFailure.get()).isNull();
      assertThat(calls).hasValue(2);
      assertThat(messages).hasValue(2);
    }
  }

  @Test
  void unavailableAfterAccountReceivedRequestDoesNotRetryCommit() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest request,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                calls.incrementAndGet();
                observer.onError(
                    Status.UNAVAILABLE.withDescription("Response lost").asRuntimeException());
              }
            });
    try (var client = client(server)) {
      client.init();
      assertThatThrownBy(
              () -> client.commit(CapacityAdmissionTestFixture.playerRequest(), deadline()))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
      assertThat(calls).hasValue(1);
    } finally {
      stop(server);
    }
  }

  @Test
  void resolverMethodTimeoutShortensStandardTlsChannelButNotCapacityChannel() throws Exception {
    var observedMillis = new AtomicLong(-1);
    var releaseStalled = new CountDownLatch(1);
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest request,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                long remaining =
                    Objects.requireNonNull(Context.current().getDeadline())
                        .timeRemaining(TimeUnit.MILLISECONDS);
                observedMillis.set(remaining);
                if (remaining < 1_000) {
                  // Stall a short-deadline call so only its deadline can end it.
                  try {
                    if (!releaseStalled.await(10, TimeUnit.SECONDS)) {
                      observer.onError(Status.ABORTED.asRuntimeException());
                      return;
                    }
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                  }
                }
                // A recognizable response, distinct from a client-side timeout.
                observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
              }
            });
    var resolver =
        new ServiceConfigNameResolverProvider(
            server.getPort(), "capacity-timeout-test", Map.of("timeout", "0.05s"));
    var registry = NameResolverRegistry.getDefaultRegistry();
    registry.register(resolver);
    try {
      String target = resolver.getDefaultScheme() + ":///account";
      var tls = pki.clientProperties(directory, pki.identity("client"));
      var factory = new GrpcChannelFactory();
      var wire =
          TenantCapacityAdmissionGrpcCodec.toRequest(CapacityAdmissionTestFixture.playerRequest());
      for (boolean dedicated : new boolean[] {false, true}) {
        var channel =
            dedicated
                ? factory.buildChannelWithoutRetries(target, 6565, tls, true)
                : factory.buildChannel(target, 6565, tls, true);
        try {
          var stub = AccountServiceGrpc.newBlockingStub(channel);
          // Warm the channel with an RPC that has no resolver method timeout.
          assertThatThrownBy(() ->
                  stub.withDeadlineAfter(5, TimeUnit.SECONDS)
                      .getProfile(
                          net.firedevops.firemud.account.v1.GetProfileRequest.getDefaultInstance()))
              .isInstanceOfSatisfying(
                  StatusRuntimeException.class,
                  failure ->
                      assertThat(failure.getStatus().getCode())
                          .isNotEqualTo(Status.Code.DEADLINE_EXCEEDED));
          observedMillis.set(-1);
          assertThatThrownBy(() ->
                  stub.withDeadlineAfter(5, TimeUnit.SECONDS).commitTenantCapacityAdmission(wire))
              .isInstanceOfSatisfying(
                  StatusRuntimeException.class,
                  failure ->
                      assertThat(failure.getStatus().getCode())
                          .isEqualTo(
                              dedicated
                                  ? Status.Code.FAILED_PRECONDITION
                                  : Status.Code.DEADLINE_EXCEEDED));
          // The deadline Account saw shows which bound applied to each channel.
          if (dedicated) {
            assertThat(observedMillis.get()).isGreaterThan(1_000);
          } else {
            assertThat(observedMillis.get()).isBetween(0L, 50L);
          }
        } finally {
          channel.shutdownNow();
          assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
      }
    } finally {
      releaseStalled.countDown();
      registry.deregister(resolver);
      stop(server);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void liveRetainedReadsStopAtOriginalOperationDeadline(boolean expiresAfterReservation)
      throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var clock = Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC);
    var elapsedMillis = new AtomicLong();
    var operation = testDeadline(elapsedMillis);
    var commits = new AtomicInteger();
    var reservations = new AtomicInteger();
    var outcomes = new AtomicInteger();
    var channelFactory = new CallOptionsCapturingChannelFactory();

    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                commits.incrementAndGet();
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
              }

              @Override
              public void readTenantCapacityAdmissionReservation(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                reservations.incrementAndGet();
                assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire)).isEqualTo(request);
                elapsedMillis.set(OperationDeadline.MAX_MILLIS);
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
              }

              @Override
              public void readTenantCapacityAdmissionOutcome(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                outcomes.incrementAndGet();
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
              }
            });
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      int priorCalls = channelFactory.callsCreated.get();
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  claimDeadline -> {
                    assertThat(claimDeadline.remainingNanos())
                        .isPositive()
                        .isLessThanOrEqualTo(operation.remainingNanos());
                    assertThat(claimDeadline.isExpired()).isFalse();
                    if (!expiresAfterReservation) elapsedMillis.set(OperationDeadline.MAX_MILLIS);
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.READ_RETAINED, ignored -> {});
                  }))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(commits).hasValue(0);
      assertThat(reservations).hasValue(expiresAfterReservation ? 1 : 0);
      assertThat(outcomes).hasValue(0);
      assertThat(channelFactory.callsCreated.get() - priorCalls)
          .isEqualTo(expiresAfterReservation ? 1 : 0);
    } finally {
      stop(server);
    }
  }

  @Test
  void retainedReservationRecomputesTheWallBoundAfterAuthorization() throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var base = CapacityAdmissionTestFixture.NOW;
    var now = new AtomicReference<>(base);
    var elapsedMillis = new AtomicLong();
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void readTenantCapacityAdmissionReservation(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
              }
            });
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      var operation = testDeadline(elapsedMillis).withWallLimit(clock, base.plusSeconds(4));
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  ignored -> {
                    elapsedMillis.set(200);
                    now.set(base.plusSeconds(1));
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.READ_RETAINED, unused -> {});
                  }))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.PERMISSION_DENIED));
      var retainedRpc =
          channelFactory.capturedDeadlines.get(
              AccountServiceGrpc.getReadTenantCapacityAdmissionReservationMethod()
                  .getFullMethodName());
      assertThat(retainedRpc).isNotNull();
      assertThat(retainedRpc.timeRemaining(TimeUnit.MILLISECONDS))
          .as("the fresh 200 ms ticker sample leaves exactly 3 seconds of wall budget")
          .isEqualTo(3_000L);
      assertThat(
              retainedRpc.compareTo(operation.toGrpcDeadline().offset(-800, TimeUnit.MILLISECONDS)))
          .isZero();
    } finally {
      stop(server);
    }
  }

  @Test
  void denialFoundByTheSendClaimReturnsWithoutStartingAnAccountCall() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    UUID denialId = UUID.randomUUID();
    var denial =
        new TenantCapacityAdmissionGrpcCodec.Refusal(
            TenantCapacityAdmissionGrpcCodec.Failure.CAPACITY_QUOTA_EXCEEDED, denialId);
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), channelFactory)) {
      client.init();
      int priorCalls = channelFactory.callsCreated.get();
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  CapacityAdmissionTestFixture.playerRequest(),
                  deadline(),
                  (wall, monotonic) ->
                      new AccountTenantCapacityClient.SendClaim(
                          AccountTenantCapacityClient.SendDisposition.READ_RETAINED,
                          ignored -> {
                            throw new AssertionError("A readback cannot create send custody");
                          },
                          denial)))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.CapacityRefusedException.class,
              failure -> {
                assertThat(failure.code()).isEqualTo(denial.code());
                assertThat(failure.durableDenialId()).isEqualTo(denialId);
              });
      assertThat(channelFactory.callsCreated).hasValue(priorCalls);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "false, 0, false, -1",
    "true, 0, false, -1",
    "false, 3500, false, -1",
    "false, -3500, false, -1",
    "false, -3500, true, -1",
    "false, -3500, true, 1501",
    "false, 1500, true, 1499",
    "false, 1500, true, 1501"
  })
  void lostCommitReplyFallsBackOnlyAfterReservationUnavailable(
      boolean reservationForbidden,
      long wallCorrectionMillis,
      boolean ownedRetainedRead,
      long elapsedAtFallbackCloseMillis)
      throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var commits = new AtomicInteger();
    var reservationReads = new AtomicInteger();
    var outcomeReads = new AtomicInteger();
    var requestedReservationMillis = new AtomicLong();
    var requestedOutcomeMillis = new AtomicLong();
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var now = new AtomicReference<>(CapacityAdmissionTestFixture.NOW);
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    var retainedResponse = new AtomicReference<CommitTenantCapacityAdmissionResponse>();
    var retainedResult =
        new TenantCapacityAdmission.Result(
            request.identity(),
            request.admissionAttemptId(),
            request.capacityRearmFence(),
            request.mutationDigest(),
            UUID.randomUUID(),
            1,
            request.evidence().expiresAt(),
            TenantCapacityAdmission.State.RESERVED,
            request.evidence().snapshotIdentity(),
            request.evidence().evaluationIdentity());
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                commits.incrementAndGet();
                var exactRequest = TenantCapacityAdmissionGrpcCodec.parseRequest(wire);
                assertThat(exactRequest).isEqualTo(request);
                retainedResponse.set(
                    TenantCapacityAdmissionGrpcCodec.toResponse(exactRequest, retainedResult));
                observer.onError(
                    Status.UNAVAILABLE.withDescription("Reply lost").asRuntimeException());
              }

              @Override
              public void readTenantCapacityAdmissionReservation(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire)).isEqualTo(request);
                reservationReads.incrementAndGet();
                requestedReservationMillis.set(
                    Context.current().getDeadline().timeRemaining(TimeUnit.MILLISECONDS));
                now.updateAndGet(value -> value.plusMillis(wallCorrectionMillis));
                observer.onError(
                    (reservationForbidden ? Status.PERMISSION_DENIED : Status.UNAVAILABLE)
                        .asRuntimeException());
              }

              @Override
              public void readTenantCapacityAdmissionOutcome(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                assertThat(reservationReads).hasValue(1);
                outcomeReads.incrementAndGet();
                requestedOutcomeMillis.set(
                    Context.current().getDeadline().timeRemaining(TimeUnit.MILLISECONDS));
                assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire)).isEqualTo(request);
                observer.onNext(Objects.requireNonNull(retainedResponse.get()));
                observer.onCompleted();
              }
            });
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      assertThatThrownBy(() -> client.commit(request, deadline()))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
      if (reservationForbidden) {
        assertThatThrownBy(() -> client.readRetainedReservationOrDenial(request, deadline()))
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode())
                        .isEqualTo(Status.Code.PERMISSION_DENIED));
      } else if (ownedRetainedRead) {
        var elapsedMillis = new AtomicLong();
        var operation = testDeadline(elapsedMillis).withWallLimit(clock, now.get().plusSeconds(5));
        boolean isolatedFallback = wallCorrectionMillis == 1_500;
        if (elapsedAtFallbackCloseMillis >= 0) {
          channelFactory.afterSuccessfulCallClose =
              () -> {
                if (isolatedFallback) {
                  // Move the wall back after projecting fallback at 1,500 ms. Only its
                  // monotonic cutoff remains shortened; the reservation still has 3,000 ms.
                  now.updateAndGet(value -> value.minusMillis(wallCorrectionMillis));
                }
                elapsedMillis.set(elapsedAtFallbackCloseMillis);
              };
        }
        java.util.function.Supplier<TenantCapacityAdmission.Result> read =
            () ->
                client.commitWithOwnedSendBoundary(
                    request,
                    operation,
                    ignored -> {
                      now.updateAndGet(value -> value.plusMillis(isolatedFallback ? 2_000 : 3_500));
                      return new AccountTenantCapacityClient.SendClaim(
                          AccountTenantCapacityClient.SendDisposition.READ_RETAINED, finish -> {});
                    });
        if (elapsedAtFallbackCloseMillis > 1_500) {
          assertThatThrownBy(read::get)
              .isInstanceOfSatisfying(
                  StatusRuntimeException.class,
                  failure ->
                      assertThat(failure.getStatus().getCode())
                          .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
        } else {
          assertThat(read.get()).isEqualTo(retainedResult);
        }
      } else {
        assertThat(client.readRetainedReservationOrDenial(request, deadline()))
            .isEqualTo(retainedResult);
      }
      assertThat(commits).hasValue(1);
      assertThat(reservationReads).hasValue(1);
      assertThat(outcomeReads).hasValue(reservationForbidden ? 0 : 1);
      var reservationDeadline =
          channelFactory.capturedDeadlines.get(
              AccountServiceGrpc.getReadTenantCapacityAdmissionReservationMethod()
                  .getFullMethodName());
      var outcomeDeadline =
          channelFactory.capturedDeadlines.get(
              AccountServiceGrpc.getReadTenantCapacityAdmissionOutcomeMethod().getFullMethodName());
      assertThat(reservationDeadline).isNotNull();
      if (reservationForbidden) {
        assertThat(outcomeDeadline).isNull();
      } else {
        assertThat(outcomeDeadline).isNotNull();
        assertThat(reservationDeadline.isBefore(outcomeDeadline))
            .as("the outcome fallback did not renew the reservation read deadline")
            .isFalse();
        assertThat(requestedOutcomeMillis.get()).isPositive().isLessThanOrEqualTo(5_000);
        if (wallCorrectionMillis > 0) {
          assertThat(requestedReservationMillis.get()).isGreaterThan(1_500);
          assertThat(requestedOutcomeMillis.get()).isLessThanOrEqualTo(1_500);
        }
        if (ownedRetainedRead && wallCorrectionMillis == 1_500) {
          assertThat(reservationDeadline.isExpired()).isFalse();
          assertThat(outcomeDeadline.isExpired()).isEqualTo(elapsedAtFallbackCloseMillis > 1_500);
        }
      }
    } finally {
      stop(server);
    }
  }

  @Test
  void lostCommitReplyFallsBackToDurableQuotaDenialWhenReservationIsUnavailable() throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    UUID denialId = UUID.randomUUID();
    var denial = denialResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED, denialId, true);
    var commits = new AtomicInteger();
    var reservationReads = new AtomicInteger();
    var outcomeReads = new AtomicInteger();
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                commits.incrementAndGet();
                assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire)).isEqualTo(request);
                observer.onError(
                    Status.UNAVAILABLE.withDescription("Reply lost").asRuntimeException());
              }

              @Override
              public void readTenantCapacityAdmissionReservation(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                reservationReads.incrementAndGet();
                assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire)).isEqualTo(request);
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
              }

              @Override
              public void readTenantCapacityAdmissionOutcome(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                outcomeReads.incrementAndGet();
                assertThat(reservationReads).hasValue(1);
                assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire)).isEqualTo(request);
                observer.onNext(denial);
                observer.onCompleted();
              }
            });
    try (var client = client(server)) {
      client.init();
      assertThatThrownBy(() -> client.commit(request, deadline()))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
      assertThatThrownBy(() -> client.readRetainedReservationOrDenial(request, deadline()))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.CapacityRefusedException.class,
              refusal -> {
                assertThat(refusal.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
                assertThat(refusal.durableDenialId()).isEqualTo(denialId);
              });
      assertThat(commits).hasValue(1);
      assertThat(reservationReads).hasValue(1);
      assertThat(outcomeReads).hasValue(1);
    } finally {
      stop(server);
    }
  }

  private enum RetainedReply {
    EXACT,
    WRONG_FENCE,
    MONOTONIC_EXPIRY,
    WALL_EXPIRY,
    AFTER_DECODE_EXPIRY
  }

  @ParameterizedTest
  @EnumSource(RetainedReply.class)
  void acceptsOnlyAnExactRetainedReservationWithinBothDeadlines(RetainedReply scenario)
      throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var reads = new AtomicInteger();
    var elapsedMillis = new AtomicLong();
    var now = new AtomicReference<>(CapacityAdmissionTestFixture.NOW);
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    var cutoff = now.get().plusSeconds(2);
    var operation = testDeadline(elapsedMillis).withWallLimit(clock, cutoff);
    var retainedResult =
        new TenantCapacityAdmission.Result(
            request.identity(),
            request.admissionAttemptId(),
            request.capacityRearmFence(),
            request.mutationDigest(),
            UUID.randomUUID(),
            1,
            request.evidence().expiresAt(),
            TenantCapacityAdmission.State.RESERVED,
            request.evidence().snapshotIdentity(),
            request.evidence().evaluationIdentity());
    var validReply = TenantCapacityAdmissionGrpcCodec.toResponse(request, retainedResult);
    var server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void readTenantCapacityAdmissionReservation(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                reads.incrementAndGet();
                var reply = validReply;
                if (scenario == RetainedReply.WRONG_FENCE) {
                  reply =
                      reply.toBuilder()
                          .setCommitment(
                              0,
                              reply.getCommitment(0).toBuilder()
                                  .setCapacityRearmFence(0, request.capacityRearmFence() + 1))
                          .build();
                }
                observer.onNext(reply);
                observer.onCompleted();
              }
            });
    var channelFactory = new CallOptionsCapturingChannelFactory();
    channelFactory.afterSuccessfulCallClose =
        () -> {
          if (scenario == RetainedReply.MONOTONIC_EXPIRY) elapsedMillis.set(2_000);
          if (scenario == RetainedReply.WALL_EXPIRY) now.set(cutoff.plusNanos(1));
        };
    try (var client =
            client(
                server,
                pki.clientProperties(directory, pki.identity("client")),
                channelFactory,
                clock);
        var codec = mockStatic(TenantCapacityAdmissionGrpcCodec.class, CALLS_REAL_METHODS)) {
      client.init();
      if (scenario == RetainedReply.AFTER_DECODE_EXPIRY) {
        codec
            .when(() -> TenantCapacityAdmissionGrpcCodec.requireResponse(request, validReply))
            .thenAnswer(invocation -> {
              var decoded = invocation.callRealMethod();
              elapsedMillis.set(2_000);
              return decoded;
            });
      }
      if (scenario == RetainedReply.EXACT) {
        assertThat(client.readRetainedReservationOrDenial(request, operation))
            .isEqualTo(retainedResult);
      } else {
        assertThatThrownBy(() -> client.readRetainedReservationOrDenial(request, operation))
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode())
                        .isEqualTo(
                            scenario == RetainedReply.WRONG_FENCE
                                ? Status.Code.UNKNOWN
                                : Status.Code.DEADLINE_EXCEEDED));
      }
      assertThat(reads).hasValue(1);
      // The only created call is the reservation read: no commit or outcome fallback.
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(channelFactory.capturedDeadline.get()).isNotNull();
      assertThat(operation.isExpired())
          .isEqualTo(
              scenario == RetainedReply.MONOTONIC_EXPIRY
                  || scenario == RetainedReply.AFTER_DECODE_EXPIRY);
      assertThat(now.get().isAfter(cutoff)).isEqualTo(scenario == RetainedReply.WALL_EXPIRY);
    } finally {
      stop(server);
    }
  }

  @Test
  void expiredAdmissionDeadlineCannotStartAClaimWithRemainingWallTime() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), channelFactory)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest();
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE)
                      .withLimit(Deadline.after(0, TimeUnit.NANOSECONDS)),
                  ignored -> {
                    throw new AssertionError("An expired admission cannot claim an Account send");
                  }))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(channelFactory.callsCreated).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @CsvSource({"500000,false", "1000000,false", "500000,true", "1000000,true"})
  void ownedSendAuthorizationRequiresAWholeMillisecondOnTheEffectiveDeadline(
      long remainingNanos, boolean wallMovesAfterStubProjection) throws Exception {
    var sends = new AtomicInteger();
    var server = server("account", sends, false);
    var factory = new CallOptionsCapturingChannelFactory();
    var now = new AtomicReference<>(CapacityAdmissionTestFixture.NOW);
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    var cutoff = now.get().plusSeconds(3);
    var operation = testDeadline(new AtomicLong()).withWallLimit(clock, cutoff);
    var closerWallTime = cutoff.minusNanos(remainingNanos);
    var authorizedBudget = new AtomicLong();
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), factory, clock)) {
      client.init();
      if (wallMovesAfterStubProjection) {
        // The first sample projects the stub; the second narrows the claim budget.
        when(clock.instant()).thenReturn(now.get(), closerWallTime);
      } else {
        now.set(closerWallTime);
      }
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  CapacityAdmissionTestFixture.playerRequest(),
                  operation,
                  effective -> {
                    authorizedBudget.set(effective.remainingNanos());
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.EXPIRED_UNSENT, ignored -> {});
                  }))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(authorizedBudget).hasValue(remainingNanos < 1_000_000 ? 0 : remainingNanos);
      assertThat(factory.callsCreated).hasValue(0);
      assertThat(sends).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void cancellationAtTheLocalSendGateKeepsExactClaimProofWithoutCallingAccount() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var enteringStub = new AtomicReference<Boolean>();
    try (var client =
            client(
                server, pki.clientProperties(directory, pki.identity("client")), channelFactory);
        var context = Context.current().withCancellation()) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest();
      assertThatThrownBy(() ->
              context.call(() ->
                  client.commitWithOwnedSendBoundary(
                      request,
                      deadline(),
                      (wall, monotonic) -> {
                        context.cancel(null);
                        return new AccountTenantCapacityClient.SendClaim(
                            AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW,
                            enteringStub::set);
                      })))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.SendClaimNotInvoked.class,
              proof -> {
                assertThat(proof.matches(request)).isTrue();
                assertThat(proof.getStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
              });
      assertThat(enteringStub).hasValue(false);
      assertThat(channelFactory.callsCreated).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void cancellationAfterCallSetupSettlesAnUnsentClaimWithoutCallingAccount() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var bodies = new AtomicInteger();
    channelFactory.beforeSendMessage = bodies::incrementAndGet;
    try (var client =
            client(
                server, pki.clientProperties(directory, pki.identity("client")), channelFactory);
        var context = Context.current().withCancellation()) {
      client.init();
      channelFactory.afterCallStart = () -> context.cancel(null);
      var request = CapacityAdmissionTestFixture.playerRequest();
      assertThatThrownBy(() ->
              context.call(() ->
                  client.commitWithOwnedSendBoundary(
                      request,
                      deadline(),
                      (wall, monotonic) ->
                          new AccountTenantCapacityClient.SendClaim(
                              AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW,
                              finishes::add))))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.SendClaimNotInvoked.class,
              proof -> {
                assertThat(proof.matches(request)).isTrue();
                assertThat(proof.getStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
              });
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(bodies).hasValue(0);
      assertThat(finishes).containsExactly(false);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void exactCreatingReplyOnlyReturnsBeforeOwnedWallCutoff(boolean expiresAtClose) throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var now = new AtomicReference<>(CapacityAdmissionTestFixture.NOW);
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    var cutoff = now.get().plusSeconds(2);
    var operation = testDeadline(new AtomicLong()).withWallLimit(clock, cutoff);
    channelFactory.afterSuccessfulCallClose =
        () -> now.set(expiresAtClose ? cutoff : cutoff.minusMillis(1));
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      java.util.function.Supplier<TenantCapacityAdmission.Result> commit =
          () ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  ignored ->
                      new AccountTenantCapacityClient.SendClaim(
                          AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW,
                          finishes::add));
      if (expiresAtClose) {
        assertThatThrownBy(commit::get)
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure -> {
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
                  assertThat(failure)
                      .isNotInstanceOf(AccountTenantCapacityClient.SendClaimNotInvoked.class);
                });
      } else {
        assertThat(commit.get().reservationId()).isEqualTo(ACCOUNT_RESERVATION_ID);
      }
      assertThat(channelFactory.capturedDeadline.get().isExpired()).isFalse();
      assertThat(calls).hasValue(1);
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(finishes).containsExactly(true);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void evidenceExpiryStopsCreatingBodyWithRpcDeadlineStillOpen(boolean duringCallSetup)
      throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var now = new AtomicReference<>(request.evidence().expiresAt().minusSeconds(2));
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    Runnable expireEvidence = () -> now.set(request.evidence().expiresAt());
    var bodies = new AtomicInteger();
    channelFactory.beforeSendMessage = bodies::incrementAndGet;
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      if (duringCallSetup) channelFactory.afterCallStart = expireEvidence;
      long rpcDeadline = request.evidence().expiresAt().plusSeconds(3).toEpochMilli();
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  rpcDeadline,
                  (wall, monotonic) -> {
                    if (!duringCallSetup) expireEvidence.run();
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, finishes::add);
                  }))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.SendClaimNotInvoked.class,
              proof -> {
                assertThat(proof.matches(request)).isTrue();
                assertThat(proof.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
              });
      assertThat(finishes).containsExactly(false);
      assertThat(channelFactory.callsCreated).hasValue(duringCallSetup ? 1 : 0);
      assertThat(bodies).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void earlierEffectiveCallDeadlineStopsTheCreatingBodyAfterAWallClockStep() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    Instant base = request.evidence().expiresAt().minusSeconds(10);
    var now = new AtomicReference<>(base);
    var elapsedMillis = new AtomicLong();
    var clock = mock(Clock.class);
    var samplesAfterAuthorization = new AtomicInteger(-1);
    when(clock.instant())
        .thenAnswer(ignored -> {
          // Construction and the initial send check see base. Only the third sample
          // after authorization projects the wall step onto the transport cutoff.
          if (samplesAfterAuthorization.get() >= 0
              && samplesAfterAuthorization.incrementAndGet() == 3) {
            now.set(base.plusMillis(3400));
          }
          return now.get();
        });
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    var bodies = new AtomicInteger();
    channelFactory.beforeSendMessage = bodies::incrementAndGet;
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      var operation = testDeadline(elapsedMillis).withWallLimit(clock, base.plusSeconds(4));
      var callSetupObservedExpiry = new AtomicBoolean();
      var localBudget = new AtomicReference<OperationDeadline>();
      channelFactory.afterCallStart =
          () -> {
            var effective = channelFactory.capturedDeadline.get();
            assertThat(effective.timeRemaining(TimeUnit.MILLISECONDS)).isEqualTo(600L);
            assertThat(now.get()).isEqualTo(base.plusMillis(3400));
            now.set(base);
            elapsedMillis.set(601);
            assertThat(effective.isExpired()).isTrue();
            assertThat(localBudget.get().isExpiredIncludingWallCutoff(clock)).isFalse();
            assertThat(localBudget.get().remainingNanos())
                .isEqualTo(TimeUnit.MILLISECONDS.toNanos(3399));
            assertThat(now.get()).isBefore(request.evidence().expiresAt());
            callSetupObservedExpiry.set(true);
          };
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  deadline -> {
                    assertThat(now.get()).isEqualTo(base);
                    localBudget.set(deadline);
                    samplesAfterAuthorization.set(0);
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, finishes::add);
                  }))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.SendClaimNotInvoked.class,
              proof -> {
                assertThat(proof.matches(request)).isTrue();
                assertThat(proof.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
              });
      assertThat(callSetupObservedExpiry).isTrue();
      assertThat(finishes).containsExactly(false);
      assertThat(bodies).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void shorterLiveWallBudgetAfterCallStartStopsTheCreatingBody() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var base = request.evidence().expiresAt().minusSeconds(10);
    var cutoff = base.plusSeconds(4);
    var now = new AtomicReference<>(base);
    var elapsedMillis = new AtomicLong();
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    var operation = testDeadline(elapsedMillis).withWallLimit(clock, cutoff);
    var bodies = new AtomicInteger();
    channelFactory.beforeSendMessage = bodies::incrementAndGet;
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      channelFactory.afterCallStart =
          () -> {
            var transport = channelFactory.capturedDeadline.get();
            assertThat(transport.timeRemaining(TimeUnit.MILLISECONDS)).isEqualTo(4_000L);
            now.set(base.plusSeconds(3));
            assertThat(now.get()).isBefore(cutoff);
            assertThat(operation.isExpiredIncludingWallCutoff(clock)).isFalse();
            assertThat(operation.toGrpcDeadline(clock).timeRemaining(TimeUnit.MILLISECONDS))
                .isEqualTo(1_000L);
            assertThat(transport.timeRemaining(TimeUnit.MILLISECONDS)).isEqualTo(4_000L);
          };
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  ignored ->
                      new AccountTenantCapacityClient.SendClaim(
                          AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW,
                          finishes::add)))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.SendClaimNotInvoked.class,
              proof -> {
                assertThat(proof.matches(request)).isTrue();
                assertThat(proof.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
              });
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(finishes).containsExactly(false);
      assertThat(bodies).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void slowerBodyGateWallSamplingKeepsAValidCreatingSendOpen() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var factory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var base = request.evidence().expiresAt().minusSeconds(4);
    var elapsedNanos = new AtomicLong();
    var samplesAfterAuthorization = new AtomicInteger(-1);
    var clock = mock(Clock.class);
    when(clock.instant())
        .thenAnswer(ignored -> {
          if (samplesAfterAuthorization.get() >= 0) {
            int sample = samplesAfterAuthorization.incrementAndGet();
            if (sample == 3) elapsedNanos.addAndGet(1_000);
            if (sample >= 4) elapsedNanos.addAndGet(2_000);
          }
          return base.plusNanos(elapsedNanos.get());
        });
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return elapsedNanos.get();
          }
        };
    OperationDeadline operation =
        Objects.requireNonNull(
            ReflectionTestUtils.invokeMethod(OperationDeadline.class, "testing", ticker));
    var originalCutoff = operation.toGrpcDeadline();
    var evidenceCutoff = Deadline.after(4, TimeUnit.SECONDS, ticker);
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), factory, clock)) {
      client.init();
      var result =
          client.commitWithOwnedSendBoundary(
              request,
              operation,
              claimDeadline -> {
                assertThat(claimDeadline.toGrpcDeadline()).isSameAs(originalCutoff);
                samplesAfterAuthorization.set(0);
                return new AccountTenantCapacityClient.SendClaim(
                    AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, finishes::add);
              });
      assertThat(result.identity()).isEqualTo(request.identity());
      assertThat(calls).hasValue(1);
      assertThat(finishes).containsExactly(true);
      assertThat(factory.capturedDeadline.get().isBefore(evidenceCutoff)).isTrue();
      assertThat(operation.toGrpcDeadline()).isSameAs(originalCutoff);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {400, 500})
  void pauseAfterTheSendWallSampleCannotExtendTheEvidenceWindow(long pauseMillis) throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var now = new AtomicReference<>(request.evidence().expiresAt().minusMillis(800));
    var expireAfterSample = new AtomicBoolean();
    var elapsedMillis = new AtomicLong();
    var operation = testDeadline(elapsedMillis);
    var clock = mock(Clock.class);
    when(clock.instant())
        .thenAnswer(ignored -> {
          Instant sampled = now.get();
          if (expireAfterSample.getAndSet(false)) {
            elapsedMillis.set(pauseMillis);
            now.set(sampled.plusMillis(pauseMillis));
          }
          return sampled;
        });
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    var bodies = new AtomicInteger();
    channelFactory.beforeSendMessage = bodies::incrementAndGet;
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      channelFactory.afterCallStart =
          () -> {
            assertThat(channelFactory.capturedDeadline.get().timeRemaining(TimeUnit.MILLISECONDS))
                .isEqualTo(800L);
            now.set(request.evidence().expiresAt().minusMillis(500));
            expireAfterSample.set(true);
          };
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  deadline -> {
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, finishes::add);
                  }))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.SendClaimNotInvoked.class,
              proof ->
                  assertThat(proof.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(expireAfterSample).isFalse();
      assertThat(elapsedMillis).hasValue(pauseMillis);
      assertThat(now.get().isBefore(request.evidence().expiresAt())).isEqualTo(pauseMillis < 500);
      assertThat(channelFactory.capturedDeadline.get().isExpired()).isFalse();
      assertThat(finishes).containsExactly(false);
      assertThat(bodies).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void operationDeadlineStopsCreatingBodyWhileEvidenceIsLive(boolean wallClockStep)
      throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var now = new AtomicReference<>(request.evidence().expiresAt().minusSeconds(4));
    var elapsedMillis = new AtomicLong();
    var advanceTickerAtSendWallSample = new AtomicBoolean();
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    long cutoff = now.get().toEpochMilli() + 3_000L;
    var operation = testDeadline(elapsedMillis).withWallLimit(clock, cutoff);
    when(clock.instant())
        .thenAnswer(ignored -> {
          if (advanceTickerAtSendWallSample.compareAndSet(true, false)) {
            assertThat(operation.isExpired()).isFalse();
            elapsedMillis.set(3_000L);
            assertThat(now.get()).isBefore(request.evidence().expiresAt());
          }
          return now.get();
        });
    var bodies = new AtomicInteger();
    channelFactory.beforeSendMessage = bodies::incrementAndGet;
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      channelFactory.afterCallStart =
          () -> {
            assertThat(operation.isExpired()).isFalse();
            if (wallClockStep) {
              now.set(Instant.ofEpochMilli(cutoff));
            } else {
              advanceTickerAtSendWallSample.set(true);
            }
          };
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  claimDeadline -> {
                    assertThat(claimDeadline.remainingNanos())
                        .isPositive()
                        .isLessThanOrEqualTo(operation.remainingNanos());
                    assertThat(claimDeadline.isExpired()).isFalse();
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, finishes::add);
                  }))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.SendClaimNotInvoked.class,
              proof -> {
                assertThat(proof.matches(request)).isTrue();
                assertThat(proof.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
              });
      assertThat(now.get()).isBefore(request.evidence().expiresAt());
      assertThat(elapsedMillis).hasValue(wallClockStep ? 0L : 3_000L);
      assertThat(operation.isExpired()).isEqualTo(!wallClockStep);
      assertThat(operation.isExpiredIncludingWallCutoff(clock)).isTrue();
      assertThat(finishes).containsExactly(false);
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(bodies).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void legacyClaimReportsDeadlineExceededWhenEpochConversionFindsExpiredWallCutoff()
      throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var request = CapacityAdmissionTestFixture.playerRequest();
    var clock = mock(Clock.class);
    var now = CapacityAdmissionTestFixture.NOW;
    var cutoff = now.plusSeconds(3);
    var epochConversionSampled = new AtomicBoolean();
    var walker = StackWalker.getInstance();
    when(clock.instant())
        .thenAnswer(ignored -> {
          // The earlier legacy bracket can resample after a scheduling pause.
          // Advance only when the adapter recomputes the cutoff for authorization.
          boolean projectingEpoch =
              walker.walk(frames ->
                  frames.anyMatch(frame ->
                      frame.getClassName().equals(OperationDeadline.class.getName())
                          && frame.getMethodName().equals("sampleWallProjection")));
          if (!projectingEpoch) return now;
          epochConversionSampled.set(true);
          return cutoff;
        });
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            new CallOptionsCapturingChannelFactory(),
            clock)) {
      client.init();
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  cutoff.toEpochMilli(),
                  (epoch, monotonic) -> {
                    throw new AssertionError("An expired cutoff cannot authorize a claim");
                  }))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(epochConversionSampled).isTrue();
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void creatingRpcUsesRemainingWallBudgetAfterSendClaim() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var now = new AtomicReference<>(request.evidence().expiresAt().minusSeconds(4));
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    when(clock.millis()).thenAnswer(ignored -> now.get().toEpochMilli());
    long cutoff = now.get().plusSeconds(3).toEpochMilli();
    var operation = testDeadline(new AtomicLong()).withWallLimit(clock, cutoff);
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      var result =
          client.commitWithOwnedSendBoundary(
              request,
              operation,
              claimDeadline -> {
                assertThat(claimDeadline.remainingNanos()).isEqualTo(TimeUnit.SECONDS.toNanos(3));
                now.updateAndGet(value -> value.plusMillis(1_500));
                return new AccountTenantCapacityClient.SendClaim(
                    AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, ignored -> {});
              });
      assertThat(result.identity()).isEqualTo(request.identity());
      assertThat(calls).hasValue(1);
      var rpcDeadline = channelFactory.capturedDeadline.get();
      assertThat(rpcDeadline).isNotNull();
      assertThat(rpcDeadline.timeRemaining(TimeUnit.MILLISECONDS)).isEqualTo(1_500);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "false,false,false",
    "true,false,false",
    "false,true,false",
    "true,false,true",
    "false,false,true"
  })
  void creatingResultUsesTheEffectiveTransportCutoff(
      boolean late, boolean narrowBeforeConstruction, boolean denied) throws Exception {
    var calls = new AtomicInteger();
    var factory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var denialId = UUID.randomUUID();
    var server =
        denied
            ? startServer(
                "account",
                new AccountServiceGrpc.AccountServiceImplBase() {
                  @Override
                  public void commitTenantCapacityAdmission(
                      CommitTenantCapacityAdmissionRequest wire,
                      StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                    calls.incrementAndGet();
                    observer.onNext(
                        denialResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED, denialId, true));
                    observer.onCompleted();
                  }
                })
            : server("account", calls, false);
    var base = request.evidence().expiresAt().minusSeconds(10);
    var now = new AtomicReference<>(base);
    var elapsed = new AtomicLong();
    var clock = mock(Clock.class);
    var samplesAfterAuthorization = new AtomicInteger(-1);
    when(clock.instant())
        .thenAnswer(ignored -> {
          if (samplesAfterAuthorization.get() < 0) return now.get();
          int sample = samplesAfterAuthorization.incrementAndGet();
          if (narrowBeforeConstruction) {
            if (sample == 2) return base.plusSeconds(3); // initial gate
            return base; // wall steps back before transport construction
          }
          if (sample == 3) now.set(base.plusSeconds(3));
          return now.get();
        });
    var operation = testDeadline(elapsed).withWallLimit(clock, base.plusSeconds(4));
    var cutoffAtSuccessfulClose = new AtomicLong(-1);
    factory.afterSuccessfulCallClose =
        () -> {
          cutoffAtSuccessfulClose.set(
              factory.capturedDeadline.get().timeRemaining(TimeUnit.MILLISECONDS));
          now.set(base);
          elapsed.set(late ? 1_001L : 500L);
        };
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), factory, clock)) {
      client.init();
      java.util.concurrent.Callable<TenantCapacityAdmission.Result> commit =
          () ->
              client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  ignored -> {
                    samplesAfterAuthorization.set(0);
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, finishes::add);
                  });
      if (late) {
        assertThatThrownBy(commit::call)
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure -> {
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
                  assertThat(failure)
                      .isNotInstanceOf(AccountTenantCapacityClient.SendClaimNotInvoked.class);
                });
      } else if (denied) {
        assertThatThrownBy(commit::call)
            .isInstanceOfSatisfying(
                AccountTenantCapacityClient.CapacityRefusedException.class,
                failure -> assertThat(failure.durableDenialId()).isEqualTo(denialId));
      } else {
        assertThat(commit.call().identity()).isEqualTo(request.identity());
      }
      assertThat(calls).hasValue(1);
      assertThat(finishes).containsExactly(true);
      assertThat(factory.capturedDeadline.get().isExpired()).isEqualTo(late);
      assertThat(cutoffAtSuccessfulClose).hasValue(1_000L);
      assertThat(operation.isExpiredIncludingWallCutoff(clock)).isFalse();
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void directCommitChecksWallAndTransportBeforeExposingAResult(boolean wallExpiry, boolean denied)
      throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var calls = new AtomicInteger();
    var factory = new CallOptionsCapturingChannelFactory();
    var denialId = UUID.randomUUID();
    var server =
        denied
            ? startServer(
                "account",
                new AccountServiceGrpc.AccountServiceImplBase() {
                  @Override
                  public void commitTenantCapacityAdmission(
                      CommitTenantCapacityAdmissionRequest wire,
                      StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                    calls.incrementAndGet();
                    observer.onNext(
                        denialResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED, denialId, true));
                    observer.onCompleted();
                  }
                })
            : server("account", calls, false);
    var base = request.evidence().expiresAt().minusSeconds(10);
    var now = new AtomicReference<>(base);
    var elapsedMillis = new AtomicLong();
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    var operation = testDeadline(elapsedMillis).withWallLimit(clock, base.plusSeconds(4));
    now.set(base.plusSeconds(1));
    factory.afterSuccessfulCallClose =
        () -> {
          if (wallExpiry) {
            now.set(base.plusSeconds(4));
          } else {
            now.set(base);
            elapsedMillis.set(3_001);
          }
        };
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), factory, clock)) {
      client.init();
      assertThatThrownBy(() -> client.commit(request, operation))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
                assertThat(failure)
                    .isNotInstanceOf(AccountTenantCapacityClient.SendClaimNotInvoked.class);
              });
      assertThat(calls).hasValue(1);
      assertThat(operation.isExpiredIncludingWallCutoff(clock)).isEqualTo(wallExpiry);
      assertThat(factory.capturedDeadline.get().isExpired()).isEqualTo(!wallExpiry);
    } finally {
      stop(server);
    }
  }

  @Test
  void directCommitRefusesExpiredWallCutoffWithRemainingMonotonicTime() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var now = new AtomicReference<>(request.evidence().expiresAt().minusSeconds(4));
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    long cutoff = now.get().plusSeconds(2L).toEpochMilli();
    var operation = testDeadline(new AtomicLong()).withWallLimit(clock, cutoff);
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      now.set(Instant.ofEpochMilli(cutoff));
      assertThat(operation.isExpired()).isFalse();
      assertThatThrownBy(() -> client.commit(request, operation))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(channelFactory.callsCreated).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void liveOutcomeReadStopsAtOperationDeadlineBeforeCreatingRpc() throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var denial = denialResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED, UUID.randomUUID(), true);
    var reads = new AtomicInteger();
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var clock = Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC);
    var elapsedMillis = new AtomicLong();
    long cutoff = clock.millis() + 4_000L;
    var operation = testDeadline(elapsedMillis).withWallLimit(clock, cutoff);
    var server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void readTenantCapacityAdmissionOutcome(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                reads.incrementAndGet();
                observer.onNext(denial);
                observer.onCompleted();
              }
            });
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      elapsedMillis.set(4_000L);
      assertThatThrownBy(() -> client.readRetainedAdmissionOutcomeWithinCaller(request, operation))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(clock.millis()).isLessThan(cutoff);
      assertThat(channelFactory.callsCreated).hasValue(0);
      assertThat(reads).hasValue(0);

      var freshOperation = testDeadline(elapsedMillis).withWallLimit(clock, cutoff);
      assertThatThrownBy(
              () -> client.readRetainedAdmissionOutcomeWithinCaller(request, freshOperation))
          .isInstanceOf(AccountTenantCapacityClient.CapacityRefusedException.class);
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(reads).hasValue(1);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "false,false,false",
    "false,true,false",
    "true,false,false",
    "true,true,false",
    "false,false,true",
    "true,false,true"
  })
  void retainedOutcomeUsesTheEffectiveRpcDeadlineAfterAWallCorrection(
      boolean withinCaller, boolean lateReply, boolean expiresAfterDecode) throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var denialId = UUID.randomUUID();
    var denial = denialResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED, denialId, true);
    var reads = new AtomicInteger();
    var successfulCloses = new AtomicInteger();
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var base = CapacityAdmissionTestFixture.NOW;
    var now = new AtomicReference<>(base);
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    var elapsedMillis = new AtomicLong();
    var operation = testDeadline(elapsedMillis).withWallLimit(clock, base.plusSeconds(4));
    now.set(base.plusSeconds(3));
    channelFactory.afterSuccessfulCallClose =
        () -> {
          successfulCloses.incrementAndGet();
          now.set(base);
          elapsedMillis.set(lateReply ? 1_001 : 500);
        };
    var server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void readTenantCapacityAdmissionOutcome(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                reads.incrementAndGet();
                observer.onNext(denial);
                observer.onCompleted();
              }
            });
    try (var client =
            client(
                server,
                pki.clientProperties(directory, pki.identity("client")),
                channelFactory,
                clock);
        var codec = mockStatic(TenantCapacityAdmissionGrpcCodec.class, CALLS_REAL_METHODS)) {
      client.init();
      if (expiresAfterDecode) {
        codec
            .when(() -> TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, denial))
            .thenAnswer(invocation -> {
              var decoded = invocation.callRealMethod();
              elapsedMillis.set(1_001);
              return decoded;
            });
      }
      var result =
          assertThatThrownBy(() -> {
            if (withinCaller) client.readRetainedAdmissionOutcomeWithinCaller(request, operation);
            else client.readRetainedAdmissionOutcome(request, operation);
          });
      if (lateReply || expiresAfterDecode) {
        result.isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure ->
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      } else {
        result.isInstanceOfSatisfying(
            AccountTenantCapacityClient.CapacityRefusedException.class,
            refusal -> {
              assertThat(refusal.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
              assertThat(refusal.durableDenialId()).isEqualTo(denialId);
            });
      }
      assertThat(successfulCloses).hasValue(1);
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(reads).hasValue(1);
      assertThat(operation.isExpiredIncludingWallCutoff(clock)).isFalse();
      assertThat(channelFactory.capturedDeadline.get().isExpired())
          .isEqualTo(lateReply || expiresAfterDecode);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"NEW_CALL", "START", "SEND"})
  void onlyFailuresBeforeBodyDelegationSettleTheClaimAsUnsent(String phase) throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    var request = CapacityAdmissionTestFixture.playerRequest();
    var transportFailure = Status.UNAVAILABLE.asRuntimeException();
    Runnable fail =
        () -> {
          throw transportFailure;
        };
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), channelFactory)) {
      client.init();
      switch (phase) {
        case "NEW_CALL" -> channelFactory.beforeNewCall = fail;
        case "START" -> channelFactory.afterCallStart = fail;
        case "SEND" -> channelFactory.beforeSendMessage = fail;
        default -> throw new AssertionError(phase);
      }
      var failure =
          org.assertj.core.api.Assertions.catchThrowable(() ->
              client.commitWithOwnedSendBoundary(
                  request,
                  deadline(),
                  (wall, monotonic) ->
                      new AccountTenantCapacityClient.SendClaim(
                          AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW,
                          finishes::add)));
      if (!"SEND".equals(phase)) {
        assertThat(failure)
            .isInstanceOfSatisfying(
                AccountTenantCapacityClient.SendClaimNotInvoked.class,
                proof -> {
                  assertThat(proof.matches(request)).isTrue();
                  assertThat(proof.getStatus().getCause()).isSameAs(transportFailure);
                });
        assertThat(finishes).containsExactly(false);
      } else {
        assertThat(failure).isSameAs(transportFailure);
        assertThat(finishes).containsExactly(true);
      }
      assertThat(channelFactory.callsCreated).hasValue(1);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void deadlineFromInvokedCommitDoesNotSupplyAnUninvokedClaimWitness() throws Exception {
    var calls = new AtomicInteger();
    var finishes = new CopyOnWriteArrayList<Boolean>();
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest request,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                calls.incrementAndGet();
                observer.onError(
                    Status.DEADLINE_EXCEEDED
                        .withDescription("controlled Account reply")
                        .asRuntimeException());
              }
            });
    var channelFactory = new CallOptionsCapturingChannelFactory();
    channelFactory.beforeSendMessage = () -> assertThat(finishes).isEmpty();
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), channelFactory)) {
      client.init();
      assertThatThrownBy(() ->
              client.commitWithOwnedSendBoundary(
                  CapacityAdmissionTestFixture.playerRequest(),
                  deadline(),
                  (wall, monotonic) ->
                      new AccountTenantCapacityClient.SendClaim(
                          AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW,
                          finishes::add)))
          .isNotInstanceOf(AccountTenantCapacityClient.SendClaimNotInvoked.class)
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("controlled Account reply");
              });
      assertThat(calls).hasValue(1);
      assertThat(finishes).containsExactly(true);
    } finally {
      stop(server);
    }
  }

  @Test
  void resolverRetryPolicyRetriesStandardChannelButNotCapacityCommit() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest request,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                calls.incrementAndGet();
                // No response headers/message: the service-config policy can retry this failure.
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
              }
            });
    var resolver = ServiceConfigNameResolverProvider.retryPolicy(server.getPort());
    var registry = NameResolverRegistry.getDefaultRegistry();
    registry.register(resolver);
    try {
      String target = resolver.getDefaultScheme() + ":///account";
      var tls = pki.clientProperties(directory, pki.identity("client"));
      var factory = new GrpcChannelFactory();
      var request = CapacityAdmissionTestFixture.playerRequest();
      var standard = factory.buildChannel(target, 6565, tls, true);
      try {
        assertThatThrownBy(() ->
                AccountServiceGrpc.newBlockingStub(standard)
                    .withDeadlineAfter(5, TimeUnit.SECONDS)
                    .commitTenantCapacityAdmission(
                        TenantCapacityAdmissionGrpcCodec.toRequest(request)))
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThat(calls)
            .hasValue(2); // Positive control: the resolver policy really enables replay.
      } finally {
        standard.shutdownNow();
        assertThat(standard.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
      // The client accepts only address targets, so prove the dedicated channel directly.
      var dedicated = factory.buildChannelWithoutRetries(target, 6565, tls, true);
      try {
        assertThatThrownBy(() ->
                AccountServiceGrpc.newBlockingStub(dedicated)
                    .withDeadlineAfter(5, TimeUnit.SECONDS)
                    .commitTenantCapacityAdmission(
                        TenantCapacityAdmissionGrpcCodec.toRequest(request)))
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThat(calls).hasValue(3); // Exactly one additional transport attempt, not two.
      } finally {
        dedicated.shutdownNow();
        assertThat(dedicated.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    } finally {
      registry.deregister(resolver);
      stop(server);
    }
  }

  @Test
  void nonCreatingEvidenceReachesControlledAccountAndReturnsStructuredPolicyDenial()
      throws Exception {
    AtomicInteger calls = new AtomicInteger();
    Server server = server("account", calls, false);
    try (var client = client(server)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest(false);
      assertThatThrownBy(() -> client.commit(request, deadline()))
          .isInstanceOfSatisfying(
              AccountTenantCapacityClient.CapacityRefusedException.class,
              refusal -> {
                assertThat(refusal.code())
                    .isEqualTo(TenantCapacityAdmissionGrpcCodec.Failure.TENANT_BILLING_BLOCKED);
                assertThat(refusal.durableDenialId()).isNull();
              });
      assertThat(calls).hasValue(1);
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void quotaRefusalRequiresTheAuthenticatedAccountReceipt(boolean retained) throws Exception {
    var request = CapacityAdmissionTestFixture.playerRequest();
    UUID decisionId = UUID.randomUUID();
    var response = denialResponse(request, Failure.CAPACITY_QUOTA_EXCEEDED, decisionId, retained);
    var capturedRequest = new AtomicReference<CommitTenantCapacityAdmissionRequest>();
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                capturedRequest.set(wire);
                observer.onNext(response);
                observer.onCompleted();
              }
            });
    try (var client = client(server)) {
      client.init();
      if (retained) {
        assertThatThrownBy(() -> client.commit(request, deadline()))
            .isInstanceOfSatisfying(
                AccountTenantCapacityClient.CapacityRefusedException.class,
                refusal -> {
                  assertThat(refusal.code()).isEqualTo(Failure.CAPACITY_QUOTA_EXCEEDED);
                  assertThat(refusal.durableDenialId()).isEqualTo(decisionId);
                });
      } else {
        assertThatThrownBy(() -> client.commit(request, deadline()))
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure -> {
                  assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNKNOWN);
                  assertThat(failure.getStatus().getDescription())
                      .isEqualTo("Account capacity commitment response was inexact");
                });
      }
      assertThat(capturedRequest.get())
          .isEqualTo(TenantCapacityAdmissionGrpcCodec.toRequest(request));
    } finally {
      stop(server);
    }
  }

  private static CommitTenantCapacityAdmissionResponse denialResponse(
      TenantCapacityAdmission.Request request, Failure code, UUID decisionId, boolean retained) {
    var response = TenantCapacityAdmissionGrpcCodec.toRefusal(request, code, decisionId);
    return retained
        ? response
        : response.toBuilder()
            .setRefusal(0, response.getRefusal(0).toBuilder().clearDurableDenialId())
            .build();
  }

  @Test
  void restartedClientRecoversTheOriginalQuotaDenialWithoutAnotherCommit() throws Exception {
    assertOriginalDenialRecovery(Failure.CAPACITY_QUOTA_EXCEEDED, DenialReadback.RECOVERED, false);
  }

  @Test
  void restartedClientRefusesQuotaDenialWithoutAReceiptAndDoesNotCommitAgain() throws Exception {
    assertOriginalDenialRecovery(
        Failure.CAPACITY_QUOTA_EXCEEDED, DenialReadback.MISSING_RECEIPT, false);
  }

  @Test
  void restartedClientRecoversTheOriginalExpiredEvaluationDenialWithoutAnotherCommit()
      throws Exception {
    assertOriginalDenialRecovery(
        Failure.CAPACITY_EVALUATION_EXPIRED, DenialReadback.RECOVERED, false);
  }

  @Test
  void restartedClientRecoversOriginalDenialWithFreshBudgetAfterCommitTimesOut() throws Exception {
    assertOriginalDenialRecovery(Failure.CAPACITY_QUOTA_EXCEEDED, DenialReadback.RECOVERED, true);
  }

  @Test
  void restartedClientRejectsRetainedDenialFromADifferentAttempt() throws Exception {
    assertOriginalDenialRecovery(
        Failure.CAPACITY_QUOTA_EXCEEDED, DenialReadback.DIFFERENT_ATTEMPT, false);
  }

  @Test
  void restartedClientPreservesUnavailableWhenAccountHasNoDenialAndDoesNotCommitAgain()
      throws Exception {
    assertOriginalDenialRecovery(
        Failure.CAPACITY_QUOTA_EXCEEDED, DenialReadback.UNAVAILABLE, false);
  }

  @Test
  void restartedClientRejectsCommitmentOnTheDenialReadAndDoesNotCommitAgain() throws Exception {
    assertOriginalDenialRecovery(Failure.CAPACITY_QUOTA_EXCEEDED, DenialReadback.COMMITMENT, false);
  }

  @Test
  void restartedClientRejectsReceiptlessBillingRefusalOnTheDenialRead() throws Exception {
    assertOriginalDenialRecovery(
        Failure.TENANT_BILLING_BLOCKED, DenialReadback.BILLING_REFUSAL, false);
  }

  private enum DenialReadback {
    RECOVERED,
    MISSING_RECEIPT,
    DIFFERENT_ATTEMPT,
    UNAVAILABLE,
    // Valid commit outcomes that are not a durable denial.
    COMMITMENT,
    BILLING_REFUSAL
  }

  private enum RecoveryDeadlineForm {
    LIVE_CALLER,
    EPOCH,
    FOREIGN,
    OPERATION
  }

  @ParameterizedTest
  @EnumSource(
      value = RecoveryDeadlineForm.class,
      names = {"EPOCH", "FOREIGN", "OPERATION"})
  void recoveryReadIgnoresTheExpiredAdmissionCallContext(RecoveryDeadlineForm form)
      throws Exception {
    assertOriginalDenialRecovery(
        Failure.CAPACITY_QUOTA_EXCEEDED, DenialReadback.RECOVERED, true, form);
  }

  private void assertOriginalDenialRecovery(Failure code, DenialReadback readback, boolean timeOut)
      throws Exception {
    assertOriginalDenialRecovery(code, readback, timeOut, RecoveryDeadlineForm.LIVE_CALLER);
  }

  private void assertOriginalDenialRecovery(
      Failure code, DenialReadback readback, boolean timeOut, RecoveryDeadlineForm recoveryForm)
      throws Exception {
    var clock = mock(Clock.class);
    var now = new AtomicReference<>(CapacityAdmissionTestFixture.NOW);
    when(clock.instant()).thenAnswer(ignored -> now.get());
    long originalDeadline = deadline();
    var tls = pki.clientProperties(directory, pki.identity("client"));
    var request =
        CapacityAdmissionTestFixture.playerRequest(readback != DenialReadback.BILLING_REFUSAL);
    var denialRequest =
        readback == DenialReadback.DIFFERENT_ATTEMPT
            ? new net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request(
                    request.identity(),
                    UUID.randomUUID(),
                    request.capacityRearmFence(),
                    request.targetNamespace(),
                    request.context(),
                    request.operation(),
                    request.priorShape(),
                    request.requestedShape(),
                    request.evidence(),
                    request.capacityDelta(),
                    null)
                .withDigest()
            : request;
    UUID denialId =
        (readback == DenialReadback.RECOVERED || readback == DenialReadback.DIFFERENT_ATTEMPT)
            ? UUID.randomUUID()
            : null;
    var commits = new AtomicInteger();
    var reads = new AtomicInteger();
    var failedCommit = new AtomicReference<CommitTenantCapacityAdmissionRequest>();
    var retainedRead = new AtomicReference<CommitTenantCapacityAdmissionRequest>();
    Server server =
        startServer(
            "account",
            new AccountServiceGrpc.AccountServiceImplBase() {
              @Override
              public void commitTenantCapacityAdmission(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                commits.incrementAndGet();
                failedCommit.set(wire);
                if (!timeOut) observer.onError(Status.UNAVAILABLE.asRuntimeException());
              }

              @Override
              public void readTenantCapacityAdmissionOutcome(
                  CommitTenantCapacityAdmissionRequest wire,
                  StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
                reads.incrementAndGet();
                retainedRead.set(wire);
                if (readback == DenialReadback.UNAVAILABLE) {
                  observer.onError(Failure.ENTITLEMENT_UNAVAILABLE.toStatusException());
                  return;
                }
                if (readback == DenialReadback.COMMITMENT) {
                  observer.onNext(
                      TenantCapacityAdmissionGrpcCodec.toResponse(
                          request,
                          new TenantCapacityAdmission.Result(
                              request.identity(),
                              request.admissionAttemptId(),
                              request.capacityRearmFence(),
                              request.mutationDigest(),
                              UUID.randomUUID(),
                              1,
                              request.evidence().expiresAt(),
                              TenantCapacityAdmission.State.RESERVED,
                              request.evidence().snapshotIdentity(),
                              request.evidence().evaluationIdentity())));
                  observer.onCompleted();
                  return;
                }
                if (readback == DenialReadback.BILLING_REFUSAL) {
                  observer.onNext(TenantCapacityAdmissionGrpcCodec.toRefusal(request, code, null));
                  observer.onCompleted();
                  return;
                }
                observer.onNext(
                    denialResponse(
                        denialRequest,
                        code,
                        denialId == null ? UUID.randomUUID() : denialId,
                        denialId != null));
                observer.onCompleted();
              }
            });
    try (AutoCloseable stopServer = () -> stop(server)) {
      try (var original = client(server, tls, new GrpcChannelFactory(), clock)) {
        original.init();
        assertThatThrownBy(() -> original.commit(request, originalDeadline))
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode())
                        .isEqualTo(
                            timeOut ? Status.Code.DEADLINE_EXCEEDED : Status.Code.UNAVAILABLE));
      }
      assertThat(failedCommit.get()).isEqualTo(TenantCapacityAdmissionGrpcCodec.toRequest(request));
      now.set(request.evidence().expiresAt().plusMillis(1));
      long readDeadline = now.get().plusSeconds(5).toEpochMilli();
      try (var restarted = client(server, tls, new GrpcChannelFactory(), clock)) {
        restarted.init();
        if (readback == DenialReadback.RECOVERED
            && recoveryForm != RecoveryDeadlineForm.LIVE_CALLER) {
          // A later wall cutoff does not reopen an expired live admission without a gRPC parent.
          assertThatThrownBy(() ->
                  restarted.readRetainedAdmissionOutcomeWithinCaller(
                      request, readDeadline, io.grpc.Deadline.after(-1, TimeUnit.NANOSECONDS)))
              .isInstanceOfSatisfying(
                  StatusRuntimeException.class,
                  failure ->
                      assertThat(failure.getStatus().getCode())
                          .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
          assertThat(reads).hasValue(0);
          try (var cancelled = io.grpc.Context.current().withCancellation()) {
            cancelled.cancel(null);
            var liveDeadline = io.grpc.Deadline.after(5, TimeUnit.SECONDS);
            assertThatThrownBy(() ->
                    cancelled.call(() ->
                        restarted.readRetainedAdmissionOutcomeWithinCaller(
                            request, readDeadline, liveDeadline)))
                .isInstanceOfSatisfying(
                    StatusRuntimeException.class,
                    failure ->
                        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.CANCELLED));
            assertThat(reads).hasValue(0);
          }
          // The admission call that timed out has an expired Context; recovery must still read.
          var scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
          try (var expired =
              io.grpc.Context.current().withDeadlineAfter(0, TimeUnit.NANOSECONDS, scheduler)) {
            assertThat(expired.isCancelled()).isTrue();
            assertThatThrownBy(() ->
                    expired.call(() ->
                        restarted.readRetainedAdmissionOutcomeWithinCaller(
                            request, readDeadline, io.grpc.Deadline.after(5, TimeUnit.SECONDS))))
                .isInstanceOfSatisfying(
                    StatusRuntimeException.class,
                    failure ->
                        assertThat(failure.getStatus().getCode())
                            .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
            assertThat(reads).hasValue(0);
            var refusal =
                switch (recoveryForm) {
                  case EPOCH ->
                      expired.call(
                          () -> restarted.readRetainedAdmissionDenial(request, readDeadline));
                  case FOREIGN -> {
                    Deadline foreign =
                        Deadline.after(
                            3,
                            TimeUnit.SECONDS,
                            new Deadline.Ticker() {
                              @Override
                              public long nanoTime() {
                                return 0L;
                              }
                            });
                    yield expired.call(() ->
                        restarted.readRetainedAdmissionDenial(request, readDeadline, foreign));
                  }
                  case OPERATION -> {
                    var recoveryDeadline = OperationDeadline.start(clock, readDeadline);
                    yield expired.call(
                        () -> restarted.readRetainedAdmissionDenial(request, recoveryDeadline));
                  }
                  case LIVE_CALLER -> throw new AssertionError("expected an expired caller");
                };
            assertThat(refusal).isEqualTo(new Refusal(code, denialId));
          } finally {
            scheduler.shutdownNow();
          }
        } else if (readback == DenialReadback.RECOVERED) {
          assertThat(restarted.readRetainedAdmissionDenial(request, readDeadline))
              .isEqualTo(new Refusal(code, denialId));
        } else if (readback == DenialReadback.UNAVAILABLE) {
          assertThatThrownBy(() -> restarted.readRetainedAdmissionDenial(request, readDeadline))
              .isInstanceOfSatisfying(
                  StatusRuntimeException.class,
                  failure ->
                      // The detail, not only the status, distinguishes it from a stale admission.
                      assertThat(io.grpc.protobuf.StatusProto.fromThrowable(failure))
                          .isEqualTo(
                              io.grpc.protobuf.StatusProto.fromThrowable(
                                  Failure.ENTITLEMENT_UNAVAILABLE.toStatusException())));
        } else {
          assertThatThrownBy(() -> restarted.readRetainedAdmissionDenial(request, readDeadline))
              .isInstanceOfSatisfying(
                  StatusRuntimeException.class,
                  failure -> {
                    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNKNOWN);
                    // A valid commitment is a proven outcome, just not a denial.
                    assertThat(failure.getStatus().getDescription())
                        .isEqualTo(
                            readback == DenialReadback.COMMITMENT
                                ? "Account retained admission denial was not proven"
                                : "Account retained admission outcome was not proven");
                  });
        }
      }
      assertThat(commits).hasValue(1);
      assertThat(reads).hasValue(1);
      assertThat(retainedRead.get()).isEqualTo(TenantCapacityAdmissionGrpcCodec.toRequest(request));
    }
  }

  @Test
  void localDenialReplayRequiresADurableDecisionId() {
    var denialId = UUID.randomUUID();
    var replay =
        AccountTenantCapacityClient.CapacityRefusedException.retainedAdmissionDenial(
            new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, denialId));
    assertThat(replay.code())
        .isEqualTo(TenantCapacityAdmissionGrpcCodec.Failure.CAPACITY_QUOTA_EXCEEDED);
    assertThat(replay.durableDenialId()).isEqualTo(denialId);
    var receiptless = new Refusal(Failure.TENANT_BILLING_BLOCKED, null);
    var created = new AtomicReference<RuntimeException>();
    assertThatThrownBy(() ->
            created.set(
                AccountTenantCapacityClient.CapacityRefusedException.retainedAdmissionDenial(
                    receiptless)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("A retained capacity denial requires its decision ID");
    assertThat(created.get()).isNull();
  }

  @Test
  void mismatchedTypedRefusalDoesNotBecomeAnAccountDecision() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    Server server = server("account", calls, true, serverFailure);
    try (var client = client(server)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest(false);
      assertThatThrownBy(() -> client.commit(request, deadline()))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNKNOWN))
          .satisfies(failure ->
              assertThat(Status.fromThrowable(failure).getDescription())
                  .isEqualTo("Account capacity commitment response was inexact"));
      assertThat(calls).hasValue(1);
      assertThat(serverFailure.get()).isNull();
    } finally {
      stop(server);
    }
  }

  @Test
  void wrongAccountPeerIsRejectedBeforeRequestBodyRelease() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicInteger messages = new AtomicInteger();
    Server server =
        server(
            "wrong", calls, false, new AtomicLong(), new AtomicBoolean(true), null, null, messages);
    try (var client = client(server)) {
      client.init();
      assertThatThrownBy(
              () -> client.commit(CapacityAdmissionTestFixture.playerRequest(), deadline()))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure -> {
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
                assertThat(failure.getStatus().getDescription())
                    .isEqualTo("Request requires the exact authenticated server workload identity");
              });
      assertThat(messages).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  @Test
  void changedResponseFenceLeavesTheOriginalCommitmentIndeterminate() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    Server server = server("account", calls, true, serverFailure);
    try (var client = client(server)) {
      client.init();
      assertThatThrownBy(
              () -> client.commit(CapacityAdmissionTestFixture.playerRequest(), deadline()))
          .isInstanceOf(StatusRuntimeException.class)
          .satisfies(failure ->
              assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(Status.Code.UNKNOWN))
          .satisfies(failure ->
              assertThat(Status.fromThrowable(failure).getDescription())
                  .isEqualTo("Account capacity commitment response was inexact"));
      assertThat(calls).hasValue(1);
      assertThat(serverFailure.get()).isNull();
    } finally {
      stop(server);
    }
  }

  @ParameterizedTest
  @CsvSource({"3000, 60000, 3000", "60000, 3000, 3000", "60000, 60000, 5000"})
  void successfulRpcPropagatesMinimumOfExplicitIncomingAndMaximumDeadline(
      long explicitMillis, long incomingMillis, long expectedMaximumMillis) throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicLong observedNanos = new AtomicLong();
    var channelFactory = new CallOptionsCapturingChannelFactory();
    var beforeEpochProjection = new AtomicReference<Deadline>();
    var claimMonotonicDeadline = new AtomicReference<Deadline>();
    var ingressDeadline = new AtomicReference<Deadline>();
    var capAfterIngress = new AtomicReference<Deadline>();
    var afterEpochProjection = new AtomicReference<Deadline>();
    var clock = mock(Clock.class);
    long now = CapacityAdmissionTestFixture.NOW.toEpochMilli();
    when(clock.instant()).thenReturn(CapacityAdmissionTestFixture.NOW);
    when(clock.millis()).thenReturn(now);
    // Warm the channel, then reset the sample before the measured RPC.
    Server server = server("account", calls, false, observedNanos, new AtomicBoolean(true));
    var scheduler = Executors.newSingleThreadScheduledExecutor();
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            channelFactory,
            clock)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest();
      client.commit(request, deadline());
      observedNanos.set(0);
      channelFactory.resetCapturedDeadline();
      var sendClaimDeadline = new AtomicLong();
      var incoming = Deadline.after(incomingMillis, TimeUnit.MILLISECONDS);
      try (var context = Context.current().withDeadline(incoming, scheduler)) {
        var result =
            context.call(() -> {
              var operation = OperationDeadline.start(clock, now + explicitMillis);
              ingressDeadline.set(operation.toGrpcDeadline());
              capAfterIngress.set(Deadline.after(expectedMaximumMillis, TimeUnit.MILLISECONDS));
              return client.commitWithOwnedSendBoundary(
                  request,
                  operation,
                  deadline -> {
                    claimMonotonicDeadline.set(deadline.toGrpcDeadline());
                    beforeEpochProjection.set(Deadline.after(0, TimeUnit.NANOSECONDS));
                    sendClaimDeadline.set(deadline.toEpochCutoff(clock));
                    afterEpochProjection.set(Deadline.after(0, TimeUnit.NANOSECONDS));
                    return new AccountTenantCapacityClient.SendClaim(
                        AccountTenantCapacityClient.SendDisposition.AUTHORIZE_NEW, ignored -> {});
                  });
            });
        assertThat(result.identity()).isEqualTo(request.identity());
      }
      assertThat(sendClaimDeadline.get())
          .isGreaterThan(now)
          .isLessThanOrEqualTo(now + expectedMaximumMillis);
      assertThat(calls).hasValue(2);
      // Setup and deadline conversion may consume part of the budget before delivery.
      assertThat(observedNanos.get())
          .isPositive()
          .isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(expectedMaximumMillis));
      var captured = channelFactory.capturedDeadline.get();
      assertThat(captured).isNotNull();
      assertThat(claimMonotonicDeadline.get().isBefore(captured))
          .as("transport headroom did not extend the granted deadline")
          .isFalse();
      assertThat(incoming.isBefore(captured)).as("incoming deadline was not extended").isFalse();
      assertThat(ingressDeadline.get().isBefore(captured))
          .as("the Account call did not renew its operation deadline")
          .isFalse();
      assertThat(capAfterIngress.get().isBefore(captured))
          .as("the transport used the applicable explicit or operation cap")
          .isFalse();
      var lowerBound =
          incoming
              .minimum(ingressDeadline.get())
              .minimum(capAfterIngress.get())
              .offset(-50, TimeUnit.MILLISECONDS);
      assertThat(captured.isBefore(lowerBound))
          .as("the transport kept the selected budget within deadline-conversion tolerance")
          .isFalse();
      // Bracket the explicit epoch projection. Later evidence-clock reads are unrelated.
      // The projection can truncate less than one millisecond of the selected RPC budget.
      long claimMillis = sendClaimDeadline.get() - now;
      var earliestClaim = beforeEpochProjection.get().offset(claimMillis, TimeUnit.MILLISECONDS);
      var latestClaim = afterEpochProjection.get().offset(claimMillis + 1, TimeUnit.MILLISECONDS);
      assertThat(captured.isBefore(earliestClaim)).isFalse();
      assertThat(latestClaim.isBefore(captured)).isFalse();
    } finally {
      scheduler.shutdownNow();
      stop(server);
    }
  }

  @ParameterizedTest
  @CsvSource({"1000, 60000, 1000", "3000, 60000, 3000", "60000, 3000, 3000", "60000, 60000, 5000"})
  void deadlineSelectionKeepsTheWholeChosenBudget(
      long explicitMillis, long incomingMillis, long expectedMillis) {
    var nanos = new AtomicLong();
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return nanos.get();
          }
        };
    var maximum = Deadline.after(5, TimeUnit.SECONDS, ticker);
    var incoming = Deadline.after(incomingMillis, TimeUnit.MILLISECONDS, ticker);
    var sample = Deadline.after(0, TimeUnit.NANOSECONDS, ticker);
    var selected =
        AccountTenantCapacityClient.selectDeadline(
            maximum.minimum(incoming), sample, explicitMillis, java.time.Instant.EPOCH);
    assertThat(selected.timeRemaining(TimeUnit.MILLISECONDS)).isEqualTo(expectedMillis);
  }

  @ParameterizedTest
  @CsvSource({"-9223372036854775808, 1, 0", "9223372036854775807, -1, 5000", "0, 0, 0"})
  void extremeWallClockDeadlinesRemainExpiredOrCapped(
      long absoluteMillis, long sampledMillis, long expectedMillis) {
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return 0;
          }
        };
    var sample = Deadline.after(0, TimeUnit.NANOSECONDS, ticker);
    var maximum = Deadline.after(5, TimeUnit.SECONDS, ticker);
    assertThat(
            AccountTenantCapacityClient.selectDeadline(
                    maximum, sample, absoluteMillis, java.time.Instant.ofEpochMilli(sampledMillis))
                .timeRemaining(TimeUnit.MILLISECONDS))
        .isEqualTo(expectedMillis);
  }

  @Test
  void fractionalWallClockSampleDoesNotExtendTheCallerBudget() {
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return 0;
          }
        };
    var sample = Deadline.after(0, TimeUnit.NANOSECONDS, ticker);
    var maximum = Deadline.after(5, TimeUnit.SECONDS, ticker);
    var selected =
        AccountTenantCapacityClient.selectDeadline(
            maximum, sample, 1001, java.time.Instant.ofEpochMilli(1000).plusNanos(900_000));
    assertThat(selected.timeRemaining(TimeUnit.NANOSECONDS)).isEqualTo(100_000);
  }

  @Test
  void setupDelayIsNotDeductedTwiceAndOriginalInvocationCapStillApplies() {
    var nanos = new AtomicLong();
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return nanos.get();
          }
        };
    var maximum = Deadline.after(5, TimeUnit.SECONDS, ticker);
    nanos.set(TimeUnit.SECONDS.toNanos(1)); // Pause before the paired conversion samples.
    var sample = Deadline.after(0, TimeUnit.NANOSECONDS, ticker);
    assertThat(
            AccountTenantCapacityClient.selectDeadline(
                    maximum, sample, 3000, java.time.Instant.ofEpochMilli(1000))
                .timeRemaining(TimeUnit.MILLISECONDS))
        .isEqualTo(2000);
    assertThat(
            AccountTenantCapacityClient.selectDeadline(
                    maximum, sample, 60000, java.time.Instant.ofEpochMilli(1000))
                .timeRemaining(TimeUnit.MILLISECONDS))
        .isEqualTo(4000);
    nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(200)); // Delay after sampling consumes budget.
    assertThat(
            AccountTenantCapacityClient.selectDeadline(
                    maximum, sample, 3000, java.time.Instant.ofEpochMilli(1000))
                .timeRemaining(TimeUnit.MILLISECONDS))
        .isEqualTo(1800);
  }

  @Test
  void pauseBetweenPairedClockSamplesIsSampledAgainInsteadOfSpendingTheBudget() throws Exception {
    var calls = new AtomicInteger();
    var observedNanos = new AtomicLong();
    Server server = server("account", calls, false, observedNanos, new AtomicBoolean(true));
    var armed = new AtomicBoolean();
    var advanced = new AtomicBoolean();
    var clock = mock(Clock.class);
    var afterPause = CapacityAdmissionTestFixture.NOW.plusMillis(1_500);
    when(clock.instant())
        .thenAnswer(ignored -> {
          // The first read after arming pauses between the monotonic and wall-clock samples;
          // the wall clock then stays advanced for the retried sample.
          if (armed.compareAndSet(true, false)) {
            TimeUnit.MILLISECONDS.sleep(1_500);
            advanced.set(true);
          }
          return advanced.get() ? afterPause : CapacityAdmissionTestFixture.NOW;
        });
    try (var client =
        client(
            server,
            pki.clientProperties(directory, pki.identity("client")),
            new GrpcChannelFactory(),
            clock)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest();
      var first = client.commit(request, deadline());
      armed.set(true);
      // 1.5 s remain after the pause; anchoring on the pre-pause sample would leave none.
      long absoluteDeadline = CapacityAdmissionTestFixture.NOW.toEpochMilli() + 3_000L;
      assertThat(client.commit(request, absoluteDeadline)).isEqualTo(first);
      assertThat(calls).hasValue(2);
      // Account saw at most the post-pause budget, never the pre-pause three seconds.
      assertThat(observedNanos.get())
          .isPositive()
          .isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(1_500));
    } finally {
      stop(server);
    }
  }

  @Test
  void explicitRemainingBudgetBoundsAStalledAccountCall() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicBoolean respond = new AtomicBoolean(true);
    AtomicLong observedNanos = new AtomicLong();
    var measuredSecondInvocationEntered = new CountDownLatch(1);
    Server server =
        server("account", calls, false, observedNanos, respond, measuredSecondInvocationEntered);
    try (var client = client(server)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest();
      client.commit(request, deadline());
      respond.set(false);
      // Leave dispatch headroom while still bounding this attempt below the client's five seconds.
      long explicitDeadline = CapacityAdmissionTestFixture.NOW.toEpochMilli() + 3_000L;
      assertThatThrownBy(() -> client.commit(request, explicitDeadline))
          .isInstanceOf(StatusRuntimeException.class)
          .satisfies(failure ->
              assertThat(Status.fromThrowable(failure).getCode())
                  .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(measuredSecondInvocationEntered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(calls).hasValue(2); // The timed-out invocation reached the nonresponding handler.
      assertThat(observedNanos.get()).isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(3));
    } finally {
      stop(server);
    }
  }

  @Test
  @ResourceLock(Resources.SYSTEM_PROPERTIES)
  void commitReachesItsTransportDeadlineWhileTlsReloadIsBlocked() throws Exception {
    String previousReloadPolicy = System.getProperty(TLS_RELOAD_PROPERTY);
    System.setProperty(TLS_RELOAD_PROPERTY, "true");
    try {
      var calls = new AtomicInteger();
      var respond = new AtomicBoolean(true);
      var measuredSecondInvocationEntered = new CountDownLatch(1);
      var tls = pki.clientProperties(directory, pki.identity("client"));
      var factory = new BlockingReloadChannelFactory();
      var observedNanos = new AtomicLong();
      var server =
          server("account", calls, false, observedNanos, respond, measuredSecondInvocationEntered);
      try (AutoCloseable stopServer = () -> stop(server)) {
        var client = client(server, tls, factory);
        var executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
        try (AutoCloseable stopClient =
            () -> {
              factory.releaseReload.countDown();
              executor.shutdownNow();
              stopReloadingClient(client, factory);
              assertThat(executor.awaitTermination(5, TimeUnit.SECONDS))
                  .as("capacity RPC worker terminated")
                  .isTrue();
            }) {
          client.init();
          assertThat(factory.singleAttemptBuilds).hasValue(1);
          assertThat(factory.standardBuilds).hasValue(0);
          var request = CapacityAdmissionTestFixture.playerRequest();
          client.commit(request, deadline());
          respond.set(false);
          try {
            Files.writeString(Path.of(tls.getCertChain()), "\n", StandardOpenOption.APPEND);
            assertThat(factory.reloadStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(factory.singleAttemptBuilds).hasValue(2);
            assertThat(factory.standardBuilds).hasValue(0);
            long explicitDeadline = CapacityAdmissionTestFixture.NOW.toEpochMilli() + 3_000L;
            var timedOut =
                executor.submit(() ->
                    assertThatThrownBy(() -> client.commit(request, explicitDeadline))
                        .isInstanceOfSatisfying(
                            StatusRuntimeException.class,
                            failure ->
                                assertThat(failure.getStatus().getCode())
                                    .isEqualTo(Status.Code.DEADLINE_EXCEEDED)));
            assertThat(measuredSecondInvocationEntered.await(4, TimeUnit.SECONDS)).isTrue();
            timedOut.get(4, TimeUnit.SECONDS);
            assertThat(factory.releaseReload.getCount()).isEqualTo(1);
            assertThat(calls).hasValue(2);
            // The deadline Account observed is the three-second budget, not the five-second cap.
            assertThat(observedNanos.get()).isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(3));
          } finally {
            factory.releaseReload.countDown();
          }
          assertThat(factory.reloadBuilt.await(5, TimeUnit.SECONDS)).isTrue();
        }
      }
    } finally {
      if (previousReloadPolicy == null) {
        System.clearProperty(TLS_RELOAD_PROPERTY);
      } else {
        System.setProperty(TLS_RELOAD_PROPERTY, previousReloadPolicy);
      }
    }
  }

  @Test
  void legacyLiveReadRefusesAnIncompatibleCallerDeadlineBeforeCreatingARpc() throws Exception {
    var calls = new AtomicInteger();
    var server = server("account", calls, false);
    var factory = new CallOptionsCapturingChannelFactory();
    var scheduler = Executors.newSingleThreadScheduledExecutor();
    var incoming = testDeadline(new AtomicLong()).toGrpcDeadline();
    try (var client =
            client(
                server,
                pki.clientProperties(directory, pki.identity("client")),
                factory,
                Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC));
        var caller = Context.ROOT.withDeadline(incoming, scheduler)) {
      client.init();
      assertThatThrownBy(() ->
              caller.call(() ->
                  client.readRetainedAdmissionOutcomeWithinCaller(
                      CapacityAdmissionTestFixture.playerRequest(), deadline(), incoming)))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(factory.callsCreated).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      scheduler.shutdownNow();
      stop(server);
    }
  }

  @Test
  void incomingDeadlineBoundsAStalledAccountCall() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AtomicBoolean respond = new AtomicBoolean(true);
    AtomicLong observedNanos = new AtomicLong();
    var measuredSecondInvocationEntered = new CountDownLatch(1);
    Server server =
        server("account", calls, false, observedNanos, respond, measuredSecondInvocationEntered);
    var scheduler = Executors.newSingleThreadScheduledExecutor();
    try (var client = client(server)) {
      client.init();
      var request = CapacityAdmissionTestFixture.playerRequest();
      client.commit(request, CapacityAdmissionTestFixture.NOW.toEpochMilli() + 60_000L);
      respond.set(false);
      assertThatThrownBy(() ->
              Context.current()
                  .withDeadlineAfter(3_000, TimeUnit.MILLISECONDS, scheduler)
                  .call(() -> client.commit(request, deadline())))
          .isInstanceOf(StatusRuntimeException.class)
          .satisfies(failure ->
              assertThat(Status.fromThrowable(failure).getCode())
                  .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(measuredSecondInvocationEntered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(calls).hasValue(2); // The incoming deadline bounded an actual in-flight call.
      assertThat(observedNanos.get()).isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(3));
    } finally {
      scheduler.shutdownNow();
      stop(server);
    }
  }

  @Test
  void expiredExplicitBudgetSendsNoAccountRequest() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    var channelFactory = new CallOptionsCapturingChannelFactory();
    Server server = server("account", calls, false);
    try (var client =
        client(server, pki.clientProperties(directory, pki.identity("client")), channelFactory)) {
      client.init();
      assertThatThrownBy(() ->
              client.commit(
                  CapacityAdmissionTestFixture.playerRequest(),
                  CapacityAdmissionTestFixture.NOW.toEpochMilli() - 1L))
          .isInstanceOf(StatusRuntimeException.class)
          .satisfies(failure ->
              assertThat(Status.fromThrowable(failure).getCode())
                  .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(channelFactory.callsCreated).hasValue(0);
      assertThat(calls).hasValue(0);
    } finally {
      stop(server);
    }
  }

  private static long deadline() {
    return CapacityAdmissionTestFixture.NOW.toEpochMilli() + 5_000L;
  }

  private static AccountTenantCapacityClient client(Server server) throws Exception {
    return client(
        server, pki.clientProperties(directory, pki.identity("client")), new GrpcChannelFactory());
  }

  private static AccountTenantCapacityClient client(
      Server server, CommonGrpcClientProperties tls, GrpcChannelFactory factory) {
    return client(
        server, tls, factory, Clock.fixed(CapacityAdmissionTestFixture.NOW, ZoneOffset.UTC));
  }

  private static AccountTenantCapacityClient client(
      Server server, CommonGrpcClientProperties tls, GrpcChannelFactory factory, Clock clock) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService("localhost:" + server.getPort());
    return new AccountTenantCapacityClient(endpoints, tls, factory, "prod", clock);
  }

  private static Server server(String identity, AtomicInteger calls, boolean wrongFence)
      throws Exception {
    return server(identity, calls, wrongFence, new AtomicLong(), new AtomicBoolean(true));
  }

  private static Server server(
      String identity,
      AtomicInteger calls,
      boolean wrongFence,
      AtomicReference<Throwable> serverFailure)
      throws Exception {
    return server(
        identity, calls, wrongFence, new AtomicLong(), new AtomicBoolean(true), serverFailure);
  }

  private static Server server(
      String identity,
      AtomicInteger calls,
      boolean wrongFence,
      AtomicLong observedNanos,
      AtomicBoolean respond)
      throws Exception {
    return server(identity, calls, wrongFence, observedNanos, respond, null, null);
  }

  private static Server server(
      String identity,
      AtomicInteger calls,
      boolean wrongFence,
      AtomicLong observedNanos,
      AtomicBoolean respond,
      CountDownLatch measuredSecondInvocationEntered)
      throws Exception {
    return server(
        identity, calls, wrongFence, observedNanos, respond, null, measuredSecondInvocationEntered);
  }

  private static Server server(
      String identity,
      AtomicInteger calls,
      boolean wrongFence,
      AtomicLong observedNanos,
      AtomicBoolean respond,
      AtomicReference<Throwable> serverFailure)
      throws Exception {
    return server(identity, calls, wrongFence, observedNanos, respond, serverFailure, null);
  }

  private static Server server(
      String identity,
      AtomicInteger calls,
      boolean wrongFence,
      AtomicLong observedNanos,
      AtomicBoolean respond,
      AtomicReference<Throwable> serverFailure,
      CountDownLatch measuredSecondInvocationEntered)
      throws Exception {
    return server(
        identity,
        calls,
        wrongFence,
        observedNanos,
        respond,
        serverFailure,
        measuredSecondInvocationEntered,
        null);
  }

  private static Server server(
      String identity,
      AtomicInteger calls,
      boolean wrongFence,
      AtomicLong observedNanos,
      AtomicBoolean respond,
      AtomicReference<Throwable> serverFailure,
      CountDownLatch measuredSecondInvocationEntered,
      AtomicInteger messages)
      throws Exception {
    UUID reservationId = ACCOUNT_RESERVATION_ID;
    var service =
        new AccountServiceGrpc.AccountServiceImplBase() {
          @Override
          public void commitTenantCapacityAdmission(
              CommitTenantCapacityAdmissionRequest wire,
              StreamObserver<CommitTenantCapacityAdmissionResponse> observer) {
            observedNanos.set(
                Objects.requireNonNull(Context.current().getDeadline())
                    .timeRemaining(TimeUnit.NANOSECONDS));
            int invocation = calls.incrementAndGet();
            if (invocation == 2 && measuredSecondInvocationEntered != null) {
              measuredSecondInvocationEntered.countDown();
            }
            if (!respond.get()) return;
            assertServerSide(
                serverFailure,
                () ->
                    assertThat(GrpcPeerIdentity.current().uri())
                        .isEqualTo("spiffe://firemud/ns/prod/sa/game-session-service"));
            var request = TenantCapacityAdmissionGrpcCodec.parseRequest(wire);
            assertServerSide(
                serverFailure,
                () ->
                    assertThat(request)
                        .isEqualTo(
                            CapacityAdmissionTestFixture.playerRequest(
                                request.evidence().permitsCreation())));
            if (!request.evidence().permitsCreation()) {
              var response =
                  TenantCapacityAdmissionGrpcCodec.toRefusal(
                      request, TenantCapacityAdmissionGrpcCodec.Failure.TENANT_BILLING_BLOCKED);
              if (wrongFence)
                response =
                    response.toBuilder()
                        .setRefusal(
                            0, response.getRefusal(0).toBuilder().setCapacityRearmFence(0, 2))
                        .build();
              observer.onNext(response);
              observer.onCompleted();
              return;
            }
            var result =
                new TenantCapacityAdmission.Result(
                    request.identity(),
                    request.admissionAttemptId(),
                    request.capacityRearmFence(),
                    request.mutationDigest(),
                    reservationId,
                    1,
                    request.evidence().expiresAt(),
                    TenantCapacityAdmission.State.RESERVED,
                    request.evidence().snapshotIdentity(),
                    request.evidence().evaluationIdentity());
            var response = TenantCapacityAdmissionGrpcCodec.toResponse(request, result);
            if (wrongFence)
              response =
                  response.toBuilder()
                      .setCommitment(
                          0, response.getCommitment(0).toBuilder().setCapacityRearmFence(0, 2))
                      .build();
            observer.onNext(response);
            observer.onCompleted();
          }
        };
    return startServer(identity, service, messages);
  }

  private static Server startServer(
      String identity, AccountServiceGrpc.AccountServiceImplBase service) throws Exception {
    return startServer(identity, service, null);
  }

  private static Server startServer(
      String identity, AccountServiceGrpc.AccountServiceImplBase service, AtomicInteger messages)
      throws Exception {
    var peer = pki.identity(identity);
    var builder =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(peer.privateKey(), peer.certificate()))
                    .trustManager(pki.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(ServerInterceptors.intercept(service, new GrpcPeerIdentityInterceptor()));
    if (messages != null) {
      builder.addStreamTracerFactory(
          new ServerStreamTracer.Factory() {
            @Override
            public ServerStreamTracer newServerStreamTracer(String method, Metadata headers) {
              return new ServerStreamTracer() {
                @Override
                public void inboundMessage(int sequence) {
                  messages.incrementAndGet();
                }
              };
            }
          });
    }
    return builder.build().start();
  }

  private static void assertServerSide(
      AtomicReference<Throwable> serverFailure, Runnable assertion) {
    try {
      assertion.run();
    } catch (AssertionError failure) {
      if (serverFailure != null) serverFailure.compareAndSet(null, failure);
      throw failure;
    }
  }

  private static void stop(Server server) throws InterruptedException {
    server.shutdownNow();
    assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  private static void stopReloadingClient(
      AccountTenantCapacityClient client, BlockingReloadChannelFactory factory) throws Exception {
    var close =
        new FutureTask<Void>(() -> {
          client.close();
          return null;
        });
    Thread.ofPlatform().daemon().start(close);
    // Independently cancel calls holding retired generations, even if close times out.
    try (AutoCloseable stopChannels =
        () -> {
          factory.channels.forEach(ManagedChannel::shutdownNow);
          for (ManagedChannel channel : factory.channels) {
            assertThat(channel.awaitTermination(2, TimeUnit.SECONDS))
                .as("capacity RPC transport terminated")
                .isTrue();
          }
        }) {
      close.get(8, TimeUnit.SECONDS);
    }
  }

  private static OperationDeadline testDeadline(AtomicLong elapsedMillis) {
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return TimeUnit.MILLISECONDS.toNanos(elapsedMillis.get());
          }
        };
    return ReflectionTestUtils.invokeMethod(OperationDeadline.class, "testing", ticker);
  }

  private static final class BlockingReloadChannelFactory extends GrpcChannelFactory {
    private final List<ManagedChannel> channels = new CopyOnWriteArrayList<>();
    private final AtomicBoolean initialBuild = new AtomicBoolean(true);
    private final AtomicInteger standardBuilds = new AtomicInteger();
    private final AtomicInteger singleAttemptBuilds = new AtomicInteger();
    private final CountDownLatch reloadStarted = new CountDownLatch(1);
    private final CountDownLatch releaseReload = new CountDownLatch(1);
    private final CountDownLatch reloadBuilt = new CountDownLatch(1);

    @Override
    public ManagedChannel buildChannel(
        String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
        throws SSLException {
      standardBuilds.incrementAndGet();
      awaitReload();
      ManagedChannel channel = super.buildChannel(target, defaultPort, properties, keepAlive);
      channels.add(channel);
      return channel;
    }

    @Override
    public ManagedChannel buildChannelWithoutRetries(
        String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
        throws SSLException {
      int builds = singleAttemptBuilds.incrementAndGet();
      awaitReload();
      ManagedChannel channel =
          super.buildChannelWithoutRetries(target, defaultPort, properties, keepAlive);
      channels.add(channel);
      if (builds > 1) reloadBuilt.countDown();
      return channel;
    }

    private void awaitReload() throws SSLException {
      if (!initialBuild.getAndSet(false)) {
        reloadStarted.countDown();
        try {
          releaseReload.await();
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new SSLException("Test reload wait interrupted", interrupted);
        }
      }
    }
  }

  private static final class CallOptionsCapturingChannelFactory extends GrpcChannelFactory {
    private final AtomicReference<Deadline> capturedDeadline = new AtomicReference<>();
    private final Map<String, Deadline> capturedDeadlines = new ConcurrentHashMap<>();
    private final AtomicInteger callsCreated = new AtomicInteger();
    private Runnable beforeNewCall;
    private Runnable afterCallStart;
    private Runnable beforeSendMessage;
    private Runnable afterSuccessfulCallClose;

    @Override
    public ManagedChannel buildChannel(
        String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
        throws SSLException {
      return new CallOptionsCapturingManagedChannel(
          super.buildChannel(target, defaultPort, properties, keepAlive), this);
    }

    @Override
    public ManagedChannel buildChannelWithoutRetries(
        String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
        throws SSLException {
      return new CallOptionsCapturingManagedChannel(
          super.buildChannelWithoutRetries(target, defaultPort, properties, keepAlive), this);
    }

    private void resetCapturedDeadline() {
      capturedDeadline.set(null);
    }
  }

  private static final class CallOptionsCapturingManagedChannel extends ManagedChannel {
    private final ManagedChannel delegate;
    private final CallOptionsCapturingChannelFactory capture;

    private CallOptionsCapturingManagedChannel(
        ManagedChannel delegate, CallOptionsCapturingChannelFactory capture) {
      this.delegate = delegate;
      this.capture = capture;
    }

    @Override
    public <RequestT, ResponseT> ClientCall<RequestT, ResponseT> newCall(
        MethodDescriptor<RequestT, ResponseT> methodDescriptor, CallOptions callOptions) {
      capture.callsCreated.incrementAndGet();
      var deadline = callOptions.getDeadline();
      capture.capturedDeadline.set(deadline);
      if (deadline != null)
        capture.capturedDeadlines.put(methodDescriptor.getFullMethodName(), deadline);
      if (capture.beforeNewCall != null) capture.beforeNewCall.run();
      var call = delegate.newCall(methodDescriptor, callOptions);
      if (capture.afterCallStart == null
          && capture.beforeSendMessage == null
          && capture.afterSuccessfulCallClose == null) return call;
      return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<>(call) {
        @Override
        public void start(Listener<ResponseT> listener, Metadata headers) {
          super.start(
              new io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener<>(
                  listener) {
                @Override
                public void onClose(Status status, Metadata trailers) {
                  if (status.isOk() && capture.afterSuccessfulCallClose != null) {
                    capture.afterSuccessfulCallClose.run();
                  }
                  super.onClose(status, trailers);
                }
              },
              headers);
          if (capture.afterCallStart != null) capture.afterCallStart.run();
        }

        @Override
        public void sendMessage(RequestT message) {
          if (capture.beforeSendMessage != null) capture.beforeSendMessage.run();
          super.sendMessage(message);
        }
      };
    }

    @Override
    public String authority() {
      return delegate.authority();
    }

    @Override
    public ManagedChannel shutdown() {
      assertThat(delegate.shutdown()).isNotNull();
      return this;
    }

    @Override
    public boolean isShutdown() {
      return delegate.isShutdown();
    }

    @Override
    public boolean isTerminated() {
      return delegate.isTerminated();
    }

    @Override
    public ManagedChannel shutdownNow() {
      assertThat(delegate.shutdownNow()).isNotNull();
      return this;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
      return delegate.awaitTermination(timeout, unit);
    }

    @Override
    public ConnectivityState getState(boolean requestConnection) {
      return delegate.getState(requestConnection);
    }

    @Override
    public void notifyWhenStateChanged(ConnectivityState source, Runnable callback) {
      delegate.notifyWhenStateChanged(source, callback);
    }

    @Override
    public void resetConnectBackoff() {
      delegate.resetConnectBackoff();
    }

    @Override
    public void enterIdle() {
      delegate.enterIdle();
    }
  }

  /** Test-only resolver that supplies one Account commit method config. */
  private static final class ServiceConfigNameResolverProvider extends NameResolverProvider {
    private final int port;
    private final String scheme;
    private final Map<String, ?> methodSettings;

    private static ServiceConfigNameResolverProvider retryPolicy(int port) {
      return new ServiceConfigNameResolverProvider(
          port,
          "capacity-retry-test",
          Map.of(
              "retryPolicy",
              Map.of(
                  "maxAttempts",
                  2.0,
                  "initialBackoff",
                  "0.01s",
                  "maxBackoff",
                  "0.01s",
                  "backoffMultiplier",
                  1.0,
                  "retryableStatusCodes",
                  List.of("UNAVAILABLE"))));
    }

    private ServiceConfigNameResolverProvider(
        int port, String scheme, Map<String, ?> methodSettings) {
      this.port = port;
      this.scheme = scheme;
      this.methodSettings = methodSettings;
    }

    @Override
    protected boolean isAvailable() {
      return true;
    }

    @Override
    protected int priority() {
      return 0; // The test-only scheme must not replace the registry's default resolver.
    }

    @Override
    public String getDefaultScheme() {
      return scheme;
    }

    @Override
    public Collection<Class<? extends SocketAddress>> getProducedSocketAddressTypes() {
      return List.of(InetSocketAddress.class);
    }

    @Override
    public NameResolver newNameResolver(URI targetUri, NameResolver.Args args) {
      if (!getDefaultScheme().equals(targetUri.getScheme())) return null;
      var methodConfig =
          new java.util.HashMap<String, Object>(
              Map.of(
                  "name",
                  List.of(
                      Map.of(
                          "service",
                          AccountServiceGrpc.SERVICE_NAME,
                          "method",
                          "CommitTenantCapacityAdmission"))));
      methodConfig.putAll(methodSettings);
      var serviceConfig =
          args.getServiceConfigParser()
              .parseServiceConfig(Map.of("methodConfig", List.of(methodConfig)));
      return new NameResolver() {
        @Override
        public String getServiceAuthority() {
          return "localhost";
        }

        @Override
        public void start(Listener2 listener) {
          listener.onResult(
              ResolutionResult.newBuilder()
                  .setAddresses(
                      List.of(new EquivalentAddressGroup(new InetSocketAddress("127.0.0.1", port))))
                  .setServiceConfig(serviceConfig)
                  .build());
        }

        @Override
        public void shutdown() {}
      };
    }
  }
}
