package net.firedevops.firemud.gamelogic.region;

import com.google.protobuf.Any;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import net.firedevops.firemud.shared.v1.ErrorDetail;

/** Builds bounded local details for an already selected status code. */
final class RegionPlanningFailure {
  private RegionPlanningFailure() {}

  static StatusRuntimeException local(Status.Code code) {
    String message = "Regional planning request failed";
    return StatusProto.toStatusRuntimeException(
        com.google.rpc.Status.newBuilder()
            .setCode(code.value())
            .setMessage(message)
            .addDetails(
                Any.pack(ErrorDetail.newBuilder().setCode(code.name()).setMessage(message).build()))
            .build());
  }
}
