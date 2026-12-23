package net.firedevops.firemud.gamesession.repository;

import com.google.protobuf.Empty;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.Root;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatchReadServiceGrpc;

/** The World-only read of the active Game Session movement barrier. */
final class CanonicalMovementDispatchReadGrpcService
    extends CanonicalMovementDispatchReadServiceGrpc.CanonicalMovementDispatchReadServiceImplBase {
  private static final String WORLD_SERVICE = "world-management-service";
  private final String namespace;
  private final Consumer<RetainedMove> requireActiveDispatch;

  CanonicalMovementDispatchReadGrpcService(
      String namespace,
      CanonicalMovementRootRepository roots,
      Function<CanonicalMovementPlan, Optional<Installation>> installations) {
    this(namespace, componentVerification(roots, installations));
  }

  /** Held ordinary callback; do not register until the ordinary live owner is installed. */
  static CanonicalMovementDispatchReadGrpcService forOrdinary(
      String namespace, CanonicalMovementReceivingOwner receivingOwner) {
    return new CanonicalMovementDispatchReadGrpcService(
        namespace, Objects.requireNonNull(receivingOwner)::requireOrdinaryDispatch);
  }

  private static Consumer<RetainedMove> componentVerification(
      CanonicalMovementRootRepository roots,
      Function<CanonicalMovementPlan, Optional<Installation>> installations) {
    Objects.requireNonNull(roots, "roots");
    Objects.requireNonNull(installations, "installations");
    return move -> {
      roots.requirePendingDispatch(move);
      installations
          .apply(move.plan())
          .orElseThrow(() -> new IllegalStateException("Region executor unavailable"))
          .requireMovementExecutor(move.plan());
    };
  }

  private CanonicalMovementDispatchReadGrpcService(
      String namespace, Consumer<RetainedMove> requireActiveDispatch) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    this.namespace = namespace;
    this.requireActiveDispatch = Objects.requireNonNull(requireActiveDispatch);
  }

  @Override
  public void verifyPendingMovementDispatch(
      CanonicalMovementDispatch request, StreamObserver<Empty> observer) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !WORLD_SERVICE.equals(peer.service())
        || !namespace.equals(peer.namespace())
        || !("spiffe://firemud/ns/" + namespace + "/sa/" + WORLD_SERVICE).equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }

    final RetainedMove move;
    try {
      move = parse(request);
    } catch (IllegalArgumentException malformed) {
      observer.onError(
          Status.INVALID_ARGUMENT.withDescription("Expected an exact move").asRuntimeException());
      return;
    }

    try {
      requireActiveDispatch.accept(move);
    } catch (IllegalStateException rejected) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Pending movement authority unavailable")
              .asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }

    observer.onNext(Empty.getDefaultInstance());
    observer.onCompleted();
  }

  private static RetainedMove parse(CanonicalMovementDispatch request) {
    if (request.getSchemaVersion() != 1
        || !request.getUnknownFields().asMap().isEmpty()
        || request.getSerializedSize() > 2048) {
      throw new IllegalArgumentException("Invalid movement dispatch request");
    }
    var plan =
        new CanonicalMovementPlan(
            parseUuid(request.getCanonicalTenantUuid()),
            parseUuid(request.getCanonicalGameInstanceUuid()),
            parseUuid(request.getPlayableStateNamespaceUuid()),
            request.getPlayableStateScope(),
            parseUuid(request.getCharacterUuid()),
            parseUuid(request.getOperationalRegionUuid()),
            request.getRegionEpoch(),
            request.getExecutorFence(),
            request.getCommandId(),
            request.getFromRoomInstanceId(),
            request.getFromLocationVersion(),
            request.getToRoomInstanceId());
    UUID effect = parseUuid(request.getEffectUuid());
    if (effect.version() != 7
        || effect.variant() != 2
        || !plan.digest().equals(request.getRequestDigest())) {
      throw new IllegalArgumentException("Invalid movement effect binding");
    }
    return new RetainedMove(plan, new Root(effect, request.getRequestDigest(), false));
  }

  private static UUID parseUuid(String value) {
    UUID uuid = UUID.fromString(value);
    if (!uuid.toString().equals(value)) {
      throw new IllegalArgumentException("Expected a canonical UUID");
    }
    return uuid;
  }
}
