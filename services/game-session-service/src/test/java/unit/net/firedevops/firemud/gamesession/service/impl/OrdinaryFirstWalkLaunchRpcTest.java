package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRefusal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerBootstrap.Open;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.gamesession.service.OrdinaryFirstWalkLaunchCoordinator.Launched;
import net.firedevops.firemud.gamesession.v1.FirstWalkLaunchOperatorServiceGrpc;
import net.firedevops.firemud.gamesession.v1.LaunchFirstWalkRealmRequest;
import net.firedevops.firemud.gamesession.v1.LaunchFirstWalkRealmResponse;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptRequest;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptResponse;
import net.firedevops.firemud.gamesession.v1.ResolveExpiredFirstWalkLaunchRequest;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki;
import org.junit.jupiter.api.Test;

/** Real loopback mTLS for the launch listener, and the Account-only receipt read. */
class OrdinaryFirstWalkLaunchRpcTest {
  private static final String WORKLOAD = "spiffe://firemud/ns/playable-dev/sa/";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private final OrdinaryFirstWalkLaunchRequest request =
      new OrdinaryFirstWalkLaunchRequest(
          new UUID(0, 1),
          new UUID(0, 2),
          new UUID(0, 3),
          new UUID(0, 4),
          91L,
          new UUID(0, 5),
          new UUID(0, 6),
          new UUID(0, 7),
          DIGEST,
          "first-world",
          "first-walk",
          "publish-workflow",
          DIGEST);
  private final OrdinaryFirstWalkLaunchResult receipt =
      new OrdinaryFirstWalkLaunchResult(
          request.operatorOperationId(),
          request.controlPlaneRequestId(),
          request.digest(),
          DIGEST,
          new UUID(0, 31),
          new UUID(0, 32),
          1L,
          DIGEST,
          new UUID(0, 33),
          DIGEST,
          new UUID(0, 34),
          DIGEST);

  @Test
  void onlyTheDedicatedOperatorCertificateReachesTheLaunch() throws Exception {
    var pki = pki();
    List<UUID> launched = new ArrayList<>();
    Server server =
        server(
                true,
                "playable-dev",
                address("127.0.0.1"),
                pki,
                operation -> {
                  launched.add(operation);
                  if (launched.size() > 1) throw new IllegalStateException("not finished");
                  return new Launched(receipt, new Open(null, DIGEST, "7"));
                })
            .start();
    try {
      var wire =
          LaunchFirstWalkRealmRequest.newBuilder()
              .setSchemaVersion(1)
              .setOperatorOperationId(request.operatorOperationId().toString())
              .build();
      for (String denied : new String[] {"game-session", "account", "unnamed"}) {
        assertThat(refusal(pki, denied, server, wire, null))
            .as(denied)
            .isEqualTo(Status.Code.PERMISSION_DENIED);
      }
      assertThat(refusal(pki, "operator", server, wire, "Bearer x"))
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      for (var malformed :
          List.of(
              wire.toBuilder().setSchemaVersion(2).build(),
              wire.toBuilder().setOperatorOperationId("not-an-operation").build(),
              wire.toBuilder().setOperatorOperationId(new UUID(0, 0).toString()).build())) {
        assertThat(refusal(pki, "operator", server, malformed, null))
            .isEqualTo(Status.Code.INVALID_ARGUMENT);
      }
      assertThat(launched).isEmpty();

      var response = call(pki, "operator", server, wire, null);
      assertThat(response.getCanonicalLaunchReceipt().toByteArray())
          .containsExactly(receipt.canonicalBytes());
      assertThat(response.getReceiptDigest()).isEqualTo(receipt.digest());
      assertThat(response.getIssuerLiveEpoch()).isEqualTo("7");
      assertThat(refusal(pki, "operator", server, wire, null)).isEqualTo(Status.Code.UNAVAILABLE);
      assertThat(launched)
          .containsExactly(request.operatorOperationId(), request.operatorOperationId());
    } finally {
      server.shutdownNow();
      assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void listenerIsOffByDefaultAndExistsOnlyOnPlayableDevLoopback() throws Exception {
    var pki = pki();
    String loopback = address("127.0.0.1");
    assertThatThrownBy(() -> server(false, "playable-dev", loopback, pki, id -> null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> server(true, "dev", loopback, pki, id -> null))
        .isInstanceOf(IllegalArgumentException.class);
    for (String host : new String[] {"0.0.0.0", "10.0.0.8"}) {
      assertThatThrownBy(() -> server(true, "playable-dev", host + ":18443", pki, id -> null))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void onlyAccountReadsAnExactFinishedReceipt() throws Exception {
    var launches = mock(OrdinaryFirstWalkLaunchRepository.class);
    var service = new FirstWalkLaunchReceiptReadGrpcService(launches);
    var wire =
        ReadFirstWalkLaunchReceiptRequest.newBuilder()
            .setSchemaVersion(1)
            .setOperatorOperationId(request.operatorOperationId().toString())
            .setRequestDigest(request.digest())
            .build();
    assertThat(read(service, "game-session-service", wire))
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(read(service, "account-service", wire)).isEqualTo(Status.Code.FAILED_PRECONDITION);
    when(launches.read(request.operatorOperationId())).thenReturn(Optional.of(launch(null)));
    assertThat(read(service, "account-service", wire)).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(
            read(
                service,
                "account-service",
                wire.toBuilder().setOperatorOperationId(new UUID(0, 0).toString()).build()))
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    when(launches.read(request.operatorOperationId()))
        .thenReturn(Optional.of(launch(receipt.canonicalBytes())));
    assertThat(read(service, "account-service", wire.toBuilder().setRequestDigest(DIGEST).build()))
        .isEqualTo(Status.Code.FAILED_PRECONDITION);
    var answer = (ReadFirstWalkLaunchReceiptResponse) read(service, "account-service", wire);
    assertThat(answer.getCanonicalLaunchReceipt().toByteArray())
        .containsExactly(receipt.canonicalBytes());
  }

  @Test
  void onlyAccountResolvesAnExpiredLaunchToItsRetainedAnswer() throws Exception {
    var launches = mock(OrdinaryFirstWalkLaunchRepository.class);
    var service = new FirstWalkLaunchReceiptReadGrpcService(launches);
    var refusal =
        new OrdinaryFirstWalkLaunchRefusal(
            request.operatorOperationId(), request.digest(), DIGEST, 1L);
    var wire =
        ResolveExpiredFirstWalkLaunchRequest.newBuilder()
            .setSchemaVersion(1)
            .setCanonicalRefusal(ByteString.copyFrom(refusal.canonicalBytes()))
            .build();
    assertThat(resolve(service, "game-session-service", wire))
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(
            resolve(
                service,
                "account-service",
                wire.toBuilder().setCanonicalRefusal(ByteString.copyFromUtf8("x")).build()))
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    verify(launches, never()).refuseExpired(any(), anyBoolean());

    doThrow(new IllegalStateException("started")).when(launches).refuseExpired(refusal, false);
    assertThat(resolve(service, "account-service", wire)).isEqualTo(Status.Code.UNAVAILABLE);

    doNothing().when(launches).refuseExpired(refusal, true);
    when(launches.readRefusal(request.operatorOperationId())).thenReturn(Optional.of(refusal));
    var refused =
        (ReadFirstWalkLaunchReceiptResponse)
            resolve(
                service, "account-service", wire.toBuilder().setActivationExcluded(true).build());
    assertThat(refused.getCanonicalRefusal()).isEqualTo(wire.getCanonicalRefusal());
    assertThat(refused.getCanonicalLaunchReceipt().isEmpty()).isTrue();
  }

  private static Object resolve(
      FirstWalkLaunchReceiptReadGrpcService service,
      String peer,
      ResolveExpiredFirstWalkLaunchRequest wire) {
    return answer(peer, observer -> service.resolveExpiredFirstWalkLaunch(wire, observer));
  }

  private OrdinaryFirstWalkLaunchRepository.Launch launch(byte[] terminal) {
    return new OrdinaryFirstWalkLaunchRepository.Launch(
        request,
        mock(StartSessionPostAuthorizationExecutionTuple.class),
        new UUID(0, 21),
        1L,
        null,
        terminal);
  }

  /** The response, or the refusal's status code. */
  private static Object read(
      FirstWalkLaunchReceiptReadGrpcService service,
      String peer,
      ReadFirstWalkLaunchReceiptRequest wire) {
    return answer(peer, observer -> service.readFirstWalkLaunchReceipt(wire, observer));
  }

  private static Object answer(
      String peer, Consumer<StreamObserver<ReadFirstWalkLaunchReceiptResponse>> call) {
    var outcome = new Object[1];
    Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY, GrpcPeerIdentity.parseUri(WORKLOAD + peer).orElseThrow())
        .run(() ->
            call.accept(
                new StreamObserver<>() {
                  @Override
                  public void onNext(ReadFirstWalkLaunchReceiptResponse value) {
                    outcome[0] = value;
                  }

                  @Override
                  public void onError(Throwable refused) {
                    outcome[0] = Status.fromThrowable(refused).getCode();
                  }

                  @Override
                  public void onCompleted() {
                    // The one value is already retained.
                  }
                }));
    return outcome[0];
  }

  private static Server server(
      boolean enabled, String namespace, String address, Pki pki, Function<UUID, Launched> launch)
      throws Exception {
    return OrdinaryFirstWalkLaunchOperatorRpcRegistration.createUnstarted(
        enabled,
        namespace,
        address,
        pki.keyManagerFactory(pki.identity("server")),
        pki.trustManagerFactory(),
        launch);
  }

  private static Pki pki() throws Exception {
    return LoopbackMtlsTestPki.createInProcess(
        "first-walk-launch-test-ca",
        new IdentitySpec("server", WORKLOAD + "game-session-service", true),
        new IdentitySpec("operator", WORKLOAD + "playable-dev-installation-operator", false),
        new IdentitySpec("game-session", WORKLOAD + "game-session-service", false),
        new IdentitySpec("account", WORKLOAD + "account-service", false),
        new IdentitySpec("unnamed", null, false));
  }

  private static String address(String host) throws Exception {
    try (var socket = new ServerSocket(0)) {
      return host + ":" + socket.getLocalPort();
    }
  }

  private static Status.Code refusal(
      Pki pki, String alias, Server server, LaunchFirstWalkRealmRequest wire, String token)
      throws Exception {
    try {
      call(pki, alias, server, wire, token);
    } catch (StatusRuntimeException refused) {
      return refused.getStatus().getCode();
    }
    throw new AssertionError(alias + " was accepted");
  }

  private static LaunchFirstWalkRealmResponse call(
      Pki pki, String alias, Server server, LaunchFirstWalkRealmRequest wire, String token)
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
    var metadata = new Metadata();
    if (token != null) {
      metadata.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), token);
    }
    try {
      return FirstWalkLaunchOperatorServiceGrpc.newBlockingStub(channel)
          .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
          .withDeadlineAfter(20, TimeUnit.SECONDS)
          .launchFirstWalkRealm(wire);
    } finally {
      channel.shutdownNow();
      channel.awaitTermination(5, TimeUnit.SECONDS);
    }
  }
}
