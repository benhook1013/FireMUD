package net.firedevops.firemud.worldmanagement.tenant;

import com.google.protobuf.Any;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import net.firedevops.firemud.common.security.PrivateMethodAccess;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import net.firedevops.firemud.worldmanagement.v1.RegionMovesServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bound only on the private World listener, never as a public Spring service. */
public final class RegionMovesGrpcService
    extends RegionMovesServiceGrpc.RegionMovesServiceImplBase {
  private static final Logger LOG = LoggerFactory.getLogger(RegionMovesGrpcService.class);

  public interface LookRoomHandler {
    ReadLookRoomResponse read(ReadLookRoomRequest request);

    ReadLookRoomsResponse readAll(ReadLookRoomsRequest request);
  }

  private final PrivateMethodAccess access;
  private final RegionMoveRepository moves;
  private final Optional<LookRoomHandler> look;

  private RegionMovesGrpcService(
      PrivateMethodAccess access, RegionMoveRepository moves, Optional<LookRoomHandler> look) {
    this.access = access;
    this.moves = moves;
    this.look = look;
  }

  static ServerServiceDefinition bind(
      String namespace, RegionMoveRepository moves, Optional<LookRoomHandler> look) {
    var access =
        new PrivateMethodAccess(
            Map.of(
                PrivateMethodAccess.workload(namespace, "game-logic-service"),
                Set.of(
                    RegionMovesServiceGrpc.getReadMoveRoutesMethod().getFullMethodName(),
                    RegionMovesServiceGrpc.getReadLookRoomMethod().getFullMethodName(),
                    RegionMovesServiceGrpc.getReadLookRoomsMethod().getFullMethodName()),
                PrivateMethodAccess.workload(namespace, "game-session-service"),
                Set.of(
                    RegionMovesServiceGrpc.getApplyMoveBatchMethod().getFullMethodName(),
                    RegionMovesServiceGrpc.getSettleRegionMethod().getFullMethodName())));
    return access.bind(new RegionMovesGrpcService(access, moves, look).bindService());
  }

  @Override
  public void readMoveRoutes(
      ReadMoveRoutesRequest request, StreamObserver<ReadMoveRoutesResponse> response) {
    handle(RegionMovesServiceGrpc.getReadMoveRoutesMethod(), response, () -> moves.routes(request));
  }

  @Override
  public void applyMoveBatch(
      ApplyMoveBatchRequest request, StreamObserver<ApplyMoveBatchResponse> response) {
    handle(
        RegionMovesServiceGrpc.getApplyMoveBatchMethod(),
        response,
        () -> moves.apply(request.getBatch()));
  }

  @Override
  public void settleRegion(
      SettleRegionRequest request, StreamObserver<SettleRegionResponse> response) {
    handle(RegionMovesServiceGrpc.getSettleRegionMethod(), response, () -> moves.settle(request));
  }

  @Override
  public void readLookRoom(
      ReadLookRoomRequest request, StreamObserver<ReadLookRoomResponse> response) {
    handle(
        RegionMovesServiceGrpc.getReadLookRoomMethod(),
        response,
        () -> look.orElseThrow(Status.UNIMPLEMENTED::asRuntimeException).read(request));
  }

  @Override
  public void readLookRooms(
      ReadLookRoomsRequest request, StreamObserver<ReadLookRoomsResponse> response) {
    handle(
        RegionMovesServiceGrpc.getReadLookRoomsMethod(),
        response,
        () -> look.orElseThrow(Status.UNIMPLEMENTED::asRuntimeException).readAll(request));
  }

  // Rebuild the detail locally. A dependency's description and trailers can contain player data.
  private static StatusRuntimeException failure(Status.Code code) {
    String message = "World regional request failed";
    return StatusProto.toStatusRuntimeException(
        com.google.rpc.Status.newBuilder()
            .setCode(code.value())
            .setMessage(message)
            .addDetails(
                Any.pack(ErrorDetail.newBuilder().setCode(code.name()).setMessage(message).build()))
            .build());
  }

  private <T> void handle(
      MethodDescriptor<?, T> method, StreamObserver<T> response, Supplier<T> work) {
    T value;
    try {
      access.requireCaller(method.getFullMethodName());
      value = work.get();
    } catch (StatusRuntimeException refused) {
      response.onError(failure(refused.getStatus().getCode()));
      return;
    } catch (IllegalArgumentException invalid) {
      response.onError(failure(Status.Code.INVALID_ARGUMENT));
      return;
    } catch (RuntimeException failed) {
      // Registration evidence unavailable is an explicit owner refusal, not a broken invariant.
      var code =
          failed instanceof WorldRuntimeInstallationRegistry.RegistryUnavailableException
              ? Status.Code.UNAVAILABLE
              : RegionMoveFailureStatus.from(failed);
      // Database exception messages may contain player data. Keep only the failure types.
      var cause = failed.getCause();
      LOG.error(
          "World RPC {} failed (code={}, failure={}, cause={})",
          method.getFullMethodName(),
          code,
          failed.getClass().getName(),
          cause == null ? "none" : cause.getClass().getName());
      // Neither non-OK status establishes whether the original mutation committed.
      response.onError(failure(code));
      return;
    }
    response.onNext(value);
    response.onCompleted();
  }
}
