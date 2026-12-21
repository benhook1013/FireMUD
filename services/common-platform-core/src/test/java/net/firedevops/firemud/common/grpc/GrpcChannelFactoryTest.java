package net.firedevops.firemud.common.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.EquivalentAddressGroup;
import io.grpc.ManagedChannel;
import io.grpc.NameResolver;
import io.grpc.NameResolverProvider;
import io.grpc.NameResolverRegistry;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.PingRequest;
import net.firedevops.firemud.gamedesign.v1.PingResponse;
import org.junit.jupiter.api.Test;

class GrpcChannelFactoryTest {
  private static final String SCHEME = "firemud-short-method-timeout";

  @Test
  void dedicatedChannelIgnoresResolverMethodTimeouts() throws Exception {
    // A call carrying the resolver's short deadline (the control) is held until cleanup, so only
    // a timeout can end it; the dedicated call answers after a delay longer than 50 ms.
    var releaseControl = new java.util.concurrent.CountDownLatch(1);
    var server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .addService(
                new GameDesignServiceGrpc.GameDesignServiceImplBase() {
                  @Override
                  public void ping(PingRequest request, StreamObserver<PingResponse> observer) {
                    try {
                      var deadline = io.grpc.Context.current().getDeadline();
                      if (deadline != null && deadline.timeRemaining(TimeUnit.SECONDS) < 1) {
                        if (!releaseControl.await(10, TimeUnit.SECONDS)) {
                          observer.onError(Status.ABORTED.asRuntimeException());
                          return;
                        }
                      } else {
                        TimeUnit.MILLISECONDS.sleep(300);
                      }
                    } catch (InterruptedException interrupted) {
                      Thread.currentThread().interrupt();
                    }
                    observer.onNext(PingResponse.getDefaultInstance());
                    observer.onCompleted();
                  }
                })
            .build()
            .start();
    var properties = new CommonGrpcClientProperties();
    properties.setPlaintext(true);
    var factory = new GrpcChannelFactory();
    var target = SCHEME + ":///capacity";
    // Each resource is released by the scope opened right after it is acquired.
    try (AutoCloseable stopServer =
            () -> assertThat(server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        AutoCloseable release = releaseControl::countDown) {
      var provider = new ShortTimeoutResolverProvider(server.getPort());
      NameResolverRegistry.getDefaultRegistry().register(provider);
      try (AutoCloseable unregister =
          () -> NameResolverRegistry.getDefaultRegistry().deregister(provider)) {
        var standard = factory.buildChannel(target, 0, properties, false);
        try (AutoCloseable stopStandard = terminate(standard)) {
          var dedicated = factory.buildChannelWithoutRetries(target, 0, properties, false);
          var executor = Executors.newSingleThreadExecutor();
          try (AutoCloseable stopDedicated = terminate(dedicated);
              AutoCloseable stopExecutor = executor::shutdownNow) {
            // Control: with no caller deadline, only the resolver's 50 ms method timeout can
            // end the standard call before the test's own wait.
            var control =
                executor.submit(() ->
                    GameDesignServiceGrpc.newBlockingStub(standard)
                        .ping(PingRequest.getDefaultInstance()));
            assertThatThrownBy(() -> control.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOfSatisfying(
                    StatusRuntimeException.class,
                    failure ->
                        assertThat(failure.getStatus().getCode())
                            .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
            assertThat(releaseControl.getCount()).as("control response still held").isOne();
            assertThat(ping(dedicated)).isEqualTo(PingResponse.getDefaultInstance());
          }
        }
      }
    }
  }

  private static PingResponse ping(ManagedChannel channel) {
    return GameDesignServiceGrpc.newBlockingStub(channel)
        .withDeadlineAfter(5, TimeUnit.SECONDS)
        .ping(PingRequest.getDefaultInstance());
  }

  private static AutoCloseable terminate(ManagedChannel channel) {
    return () -> assertThat(channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)).isTrue();
  }

  private static final class ShortTimeoutResolverProvider extends NameResolverProvider {
    private final int port;

    private ShortTimeoutResolverProvider(int port) {
      this.port = port;
    }

    @Override
    protected boolean isAvailable() {
      return true;
    }

    @Override
    protected int priority() {
      return 5;
    }

    @Override
    public String getDefaultScheme() {
      return SCHEME;
    }

    @Override
    public NameResolver newNameResolver(URI target, NameResolver.Args args) {
      if (!SCHEME.equals(target.getScheme())) return null;
      return new NameResolver() {
        @Override
        public String getServiceAuthority() {
          return "capacity";
        }

        @Override
        public void start(Listener2 listener) {
          Map<String, ?> config =
              Map.of(
                  "methodConfig", List.of(Map.of("name", List.of(Map.of()), "timeout", "0.05s")));
          listener.onResult(
              ResolutionResult.newBuilder()
                  .setAddresses(
                      List.of(new EquivalentAddressGroup(new InetSocketAddress("127.0.0.1", port))))
                  .setServiceConfig(args.getServiceConfigParser().parseServiceConfig(config))
                  .build());
        }

        @Override
        public void shutdown() {}
      };
    }
  }
}
