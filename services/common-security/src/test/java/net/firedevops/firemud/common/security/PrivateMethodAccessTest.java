package net.firedevops.firemud.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.Empty;
import io.grpc.CallOptions;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.Pki;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PrivateMethodAccessTest {
  private static final GrpcPeerIdentity WORLD =
      PrivateMethodAccess.workload("test", "world-management-service");
  private static final GrpcPeerIdentity SESSION =
      PrivateMethodAccess.workload("test", "game-session-service");
  private static final MethodDescriptor<Empty, Empty> FIRST = method("test.First/Read");
  private static final MethodDescriptor<Empty, Empty> SECOND = method("test.Second/Read");
  private final AtomicInteger handled = new AtomicInteger();

  @Test
  void requireCallerOutsideBoundHandlerIsUnauthenticated() {
    var access = new PrivateMethodAccess(Map.of(WORLD, Set.of(FIRST.getFullMethodName())));
    var failure =
        assertThrows(
            StatusRuntimeException.class, () -> access.requireCaller(FIRST.getFullMethodName()));
    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
  }

  @Test
  void rejectsCallerFromAnotherAccessInstance(@TempDir Path directory) throws Exception {
    var pki = sessionGuardPki(directory);
    // The method and permitted certificate are deliberately identical; only
    // the listener's private assertion distinguishes these access instances.
    var grants = Map.of(WORLD, Set.of(FIRST.getFullMethodName()));
    var access = new PrivateMethodAccess(grants);
    var otherAccess = new PrivateMethodAccess(grants);
    var definition =
        ServerServiceDefinition.builder(FIRST.getServiceName())
            .addMethod(
                FIRST,
                ServerCalls.asyncUnaryCall((request, observer) -> {
                  handled.incrementAndGet();
                  assertThat(access.requireCaller(FIRST.getFullMethodName())).isEqualTo(WORLD);
                  assertThat(GrpcPeerIdentity.current()).isEqualTo(WORLD);
                  try {
                    otherAccess.requireCaller(FIRST.getFullMethodName());
                    observer.onNext(request);
                    observer.onCompleted();
                  } catch (StatusRuntimeException denied) {
                    observer.onError(denied);
                  }
                }))
            .build();
    var server = sessionGuardBuilder(pki).addService(access.bind(definition)).build().start();
    try {
      assertRefused(server.getPort(), pki, "world", FIRST, Status.Code.UNAUTHENTICATED);
      assertThat(handled).hasValue(1);
    } finally {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void rejectsMissingAndStaleGrantsBeforeRegistration() {
    var access = new PrivateMethodAccess(Map.of(WORLD, Set.of(FIRST.getFullMethodName())));
    var first = service(access, FIRST);
    var second = service(access, SECOND);
    assertThatThrownBy(() -> access.bind(List.of(first, second)))
        .isInstanceOf(IllegalArgumentException.class);
    var extraGrant =
        new PrivateMethodAccess(
            Map.of(WORLD, Set.of(FIRST.getFullMethodName(), SECOND.getFullMethodName())));
    assertThatThrownBy(() -> extraGrant.bind(first)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> access.bind(second)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> access.bind(List.of(first, first)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PrivateMethodAccess(Map.of(WORLD, Set.of())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PrivateMethodAccess.workload("*", "world-management-service"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void authorizesOnlyTheExactCertificateAndMethod(@TempDir Path directory) throws Exception {
    var pki =
        LoopbackMtlsTestPki.createWithDirectSignedLeafRead(
            directory,
            "Private RPC test CA",
            new IdentitySpec(
                "server", "spiffe://firemud/ns/test/sa/entity-management-service", true),
            new IdentitySpec("world", WORLD.uri(), false),
            new IdentitySpec("other", "spiffe://firemud/ns/test/sa/account-service", false),
            new IdentitySpec("ambiguous", WORLD.uri() + ",URI:" + SESSION.uri(), false));
    assertThat(pki.identity("ambiguous").certificate().getSubjectAlternativeNames())
        .filteredOn(name -> name.getFirst().equals(6))
        .hasSize(2);

    var grants = new HashMap<GrpcPeerIdentity, Set<String>>();
    var reads = new HashSet<>(Set.of(FIRST.getFullMethodName()));
    grants.put(WORLD, reads);
    grants.put(SESSION, Set.of(SECOND.getFullMethodName()));
    var access = new PrivateMethodAccess(grants);
    var services = access.bind(List.of(service(access, FIRST), service(access, SECOND)));
    reads.add(SECOND.getFullMethodName());
    grants.clear();

    var leaf = pki.identity("server");
    var builder =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(leaf.privateKey(), leaf.certificate()))
                    .trustManager(pki.caCertificate())
                    // Let the missing-certificate case reach the interceptor. Production requires
                    // mTLS.
                    .clientAuth(ClientAuth.OPTIONAL)
                    .build());
    services.forEach(builder::addService);
    var server = builder.build().start();
    try {
      int port = server.getPort();
      assertThat(call(port, pki, "world", FIRST)).isEqualTo(Empty.getDefaultInstance());
      assertRefused(port, pki, "other", FIRST, Status.Code.PERMISSION_DENIED);
      assertRefused(port, pki, "world", SECOND, Status.Code.PERMISSION_DENIED);
      assertRefused(port, pki, null, FIRST, Status.Code.UNAUTHENTICATED);
      assertRefused(port, pki, "ambiguous", FIRST, Status.Code.UNAUTHENTICATED);
      assertThat(handled).hasValue(1);
    } finally {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void rejectsServerSessionBeforeAuthorizedCertificateReachesHandler(@TempDir Path directory)
      throws Exception {
    var pki = sessionGuardPki(directory);
    var access = new PrivateMethodAccess(Map.of(WORLD, Set.of(FIRST.getFullMethodName())));
    var server =
        sessionGuardBuilder(pki)
            .intercept(
                new ServerInterceptor() {
                  @Override
                  public <Q, R> ServerCall.Listener<Q> interceptCall(
                      ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
                    return Contexts.interceptCall(
                        SessionContext.grpcContextWith(sessionClaims()), call, headers, next);
                  }
                })
            .addService(access.bind(service(access, FIRST)))
            .build()
            .start();
    try {
      assertRefused(server.getPort(), pki, "world", FIRST, Status.Code.PERMISSION_DENIED);
      assertThat(handled).hasValue(0);
    } finally {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void rejectsSessionIntroducedInsideAuthorizedHandler(@TempDir Path directory) throws Exception {
    var pki = sessionGuardPki(directory);
    var access = new PrivateMethodAccess(Map.of(WORLD, Set.of(FIRST.getFullMethodName())));
    var definition =
        ServerServiceDefinition.builder(FIRST.getServiceName())
            .addMethod(
                FIRST,
                ServerCalls.asyncUnaryCall((request, observer) -> {
                  handled.incrementAndGet();
                  assertThat(access.requireCaller(FIRST.getFullMethodName())).isEqualTo(WORLD);
                  SessionContext.grpcContextWith(sessionClaims())
                      .run(() -> {
                        assertThat(SessionContext.hasAuthenticatedCallerContext()).isTrue();
                        try {
                          access.requireCaller(FIRST.getFullMethodName());
                          observer.onNext(request);
                          observer.onCompleted();
                        } catch (StatusRuntimeException denied) {
                          observer.onError(denied);
                        }
                      });
                }))
            .build();
    var server = sessionGuardBuilder(pki).addService(access.bind(definition)).build().start();
    try {
      assertRefused(server.getPort(), pki, "world", FIRST, Status.Code.PERMISSION_DENIED);
      assertThat(handled).hasValue(1);
    } finally {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static SessionClaims sessionClaims() {
    return new SessionClaims(
        "70b2554a-0b39-44c4-bfba-f178f61dbb60",
        List.of("platformAdmin"),
        Map.of(),
        false,
        null,
        null);
  }

  private static Pki sessionGuardPki(Path directory) throws Exception {
    return LoopbackMtlsTestPki.createWithDirectSignedLeafRead(
        directory,
        "Private RPC session test CA",
        new IdentitySpec("server", "spiffe://firemud/ns/test/sa/entity-management-service", true),
        new IdentitySpec("world", WORLD.uri(), false));
  }

  private static NettyServerBuilder sessionGuardBuilder(Pki pki) throws Exception {
    var leaf = pki.identity("server");
    return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
        .sslContext(
            GrpcSslContexts.configure(
                    SslContextBuilder.forServer(leaf.privateKey(), leaf.certificate()))
                .trustManager(pki.caCertificate())
                .clientAuth(ClientAuth.REQUIRE)
                .build());
  }

  private ServerServiceDefinition service(
      PrivateMethodAccess access, MethodDescriptor<Empty, Empty> method) {
    return ServerServiceDefinition.builder(method.getServiceName())
        .addMethod(
            method,
            ServerCalls.asyncUnaryCall((request, observer) -> {
              handled.incrementAndGet();
              var peer = access.requireCaller(method.getFullMethodName());
              assertThat(peer).isEqualTo(GrpcPeerIdentity.current());
              var other = method == FIRST ? SECOND : FIRST;
              assertThrows(
                  StatusRuntimeException.class,
                  () -> access.requireCaller(other.getFullMethodName()));
              observer.onNext(request);
              observer.onCompleted();
            }))
        .build();
  }

  private static MethodDescriptor<Empty, Empty> method(String name) {
    var marshaller = ProtoUtils.marshaller(Empty.getDefaultInstance());
    return MethodDescriptor.<Empty, Empty>newBuilder()
        .setType(MethodDescriptor.MethodType.UNARY)
        .setFullMethodName(name)
        .setRequestMarshaller(marshaller)
        .setResponseMarshaller(marshaller)
        .build();
  }

  private static void assertRefused(
      int port, Pki pki, String alias, MethodDescriptor<Empty, Empty> method, Status.Code expected)
      throws Exception {
    var failure = assertThrows(StatusRuntimeException.class, () -> call(port, pki, alias, method));
    assertThat(failure.getStatus().getCode()).isEqualTo(expected);
    var status = StatusProto.fromThrowable(failure);
    assertThat(status.getMessage()).isEqualTo("Private RPC refused");
    assertThat(status.getDetailsCount()).isOne();
    assertThat(status.getDetails(0).unpack(ErrorDetail.class))
        .isEqualTo(
            ErrorDetail.newBuilder()
                .setCode(expected.name())
                .setMessage("Private RPC refused")
                .build());
  }

  private static Empty call(int port, Pki pki, String alias, MethodDescriptor<Empty, Empty> method)
      throws Exception {
    var tls = GrpcSslContexts.forClient().trustManager(pki.caCertificate());
    if (alias != null) {
      var client = pki.identity(alias);
      tls.keyManager(client.privateKey(), client.certificate(), pki.caCertificate());
    }
    var channel = NettyChannelBuilder.forAddress("127.0.0.1", port).sslContext(tls.build()).build();
    try {
      return ClientCalls.blockingUnaryCall(
          channel,
          method,
          CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS),
          Empty.getDefaultInstance());
    } finally {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }
}
