package net.firedevops.firemud.gamelogic.region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class RegionPlanningFailureTest {
  @ParameterizedTest
  @EnumSource(
      value = Status.Code.class,
      names = {"INVALID_ARGUMENT", "UNAVAILABLE", "INTERNAL"})
  void returnsOnlyTheSelectedCodeAndFixedLocalDetail(Status.Code code) throws Exception {
    var failure = RegionPlanningFailure.local(code);
    var message = "Regional planning request failed";
    assertEquals(code, failure.getStatus().getCode());
    assertNull(failure.getCause());
    var details = StatusProto.fromThrowable(failure);
    assertEquals(code.value(), details.getCode());
    assertEquals(1, details.getDetailsCount());
    assertEquals(message, failure.getStatus().getDescription());
    assertEquals(message, details.getMessage());
    assertEquals(
        ErrorDetail.newBuilder().setCode(code.name()).setMessage(message).build(),
        details.getDetails(0).unpack(ErrorDetail.class));
  }
}
