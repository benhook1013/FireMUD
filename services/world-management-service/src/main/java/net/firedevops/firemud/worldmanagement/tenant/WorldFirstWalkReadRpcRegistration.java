package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkIssuerCohortRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkIssuerCohortResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstanceReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkIssuerCohortReadServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * World's two first-walk registration reads for Game Session in {@code playable-dev}. They answer
 * what was current when read; they grant no write and carry no end-user context.
 */
public final class WorldFirstWalkReadRpcRegistration {
  private WorldFirstWalkReadRpcRegistration() {}

  /** The private listener. The caller starts and stops it. */
  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String privateAddress,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      WorldFirstWalkInstallationRegistry registry) {
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        enabled,
        namespace,
        privateAddress,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.WORLD_FIRST_WALK_READ,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        services(lifecycle, registry));
  }

  static List<ServerServiceDefinition> services(
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      WorldFirstWalkInstallationRegistry registry) {
    return List.of(
        new InstanceRead(lifecycle, new WorldFirstWalkConsumerGuard(registry)).bindService(),
        new IssuerCohortRead(registry).bindService());
  }

  private static final class InstanceRead
      extends WorldFirstWalkInstanceReadServiceGrpc.WorldFirstWalkInstanceReadServiceImplBase {
    private final WorldCanonicalInstanceLifecycleReadRepository lifecycle;
    private final WorldFirstWalkConsumerGuard guard;

    InstanceRead(
        WorldCanonicalInstanceLifecycleReadRepository lifecycle,
        WorldFirstWalkConsumerGuard guard) {
      this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
      this.guard = guard;
    }

    @Override
    public void readCurrentFirstWalkInstance(
        ReadCurrentFirstWalkInstanceRequest wire,
        StreamObserver<ReadCurrentFirstWalkInstanceResponse> observer) {
      answer(
          observer,
          () -> {
            var request = exact(() -> FirstWalkInstanceSourceCodec.fromRequest(wire));
            return FirstWalkInstanceSourceCodec.toResponse(
                request,
                lifecycle
                    .readFirstWalk(request, guard)
                    .orElseThrow(
                        () -> new RegistryUnavailableException("No exact World instance")));
          });
    }
  }

  private static final class IssuerCohortRead
      extends WorldFirstWalkIssuerCohortReadServiceGrpc
          .WorldFirstWalkIssuerCohortReadServiceImplBase {
    private final WorldFirstWalkInstallationRegistry registry;

    IssuerCohortRead(WorldFirstWalkInstallationRegistry registry) {
      this.registry = registry;
    }

    @Override
    public void readCurrentFirstWalkIssuerCohort(
        ReadCurrentFirstWalkIssuerCohortRequest wire,
        StreamObserver<ReadCurrentFirstWalkIssuerCohortResponse> observer) {
      answer(
          observer,
          () -> {
            exact(() -> FirstWalkIssuerCohortSourceCodec.requireRequest(wire));
            var current = registry.current();
            return FirstWalkIssuerCohortSourceCodec.respond(
                wire, current.identity(), current.artifact().cohortBytes());
          });
    }
  }

  private static <T> T exact(Supplier<T> decode) {
    try {
      return decode.get();
    } catch (IllegalArgumentException | IllegalStateException malformed) {
      throw Status.INVALID_ARGUMENT
          .withDescription("Exact first-walk read request required")
          .asRuntimeException();
    }
  }

  private static <T> void answer(StreamObserver<T> observer, Supplier<T> read) {
    final T response;
    try {
      requireGameSession();
      response = read.get();
    } catch (io.grpc.StatusRuntimeException refused) {
      observer.onError(refused);
      return;
    } catch (RuntimeException failure) {
      boolean refused =
          failure instanceof IllegalArgumentException
              || (failure instanceof IllegalStateException
                  && !(failure
                          instanceof
                          WorldRuntimeInstallationRegistry.RegistryUnavailableException registry
                      && registry.storageUnavailable()));
      observer.onError(
          (refused
                  ? Status.FAILED_PRECONDITION.withDescription(
                      "Current first-walk registration is unavailable")
                  : Status.UNAVAILABLE.withDescription(
                      "First-walk registration storage is unavailable"))
              .asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  private static void requireGameSession() {
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !peer.isService("game-session-service")
        || !peer.isInNamespace(WorldFirstWalkInstallationArtifact.NAMESPACE)
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null
        || TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw Status.PERMISSION_DENIED
          .withDescription("Exact playable-dev Game Session workload required")
          .asRuntimeException();
    }
  }
}
