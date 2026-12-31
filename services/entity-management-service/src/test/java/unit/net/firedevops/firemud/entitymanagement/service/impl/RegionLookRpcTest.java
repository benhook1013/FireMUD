package net.firedevops.firemud.entitymanagement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.google.protobuf.Any;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RegionLookRpcTest {
  @Test
  void replacesDescriptionsAndTrailersWithOneLocalDetail() {
    var trailers = new Metadata();
    trailers.put(Metadata.Key.of("source", Metadata.ASCII_STRING_MARSHALLER), "private");
    checkFailure(
        Status.FAILED_PRECONDITION.withDescription("dependency").asRuntimeException(trailers),
        Status.Code.FAILED_PRECONDITION);
  }

  @Test
  void hidesUnexpectedFailuresBehindUnavailable() {
    checkFailure(new IllegalStateException("dependency"), Status.Code.UNAVAILABLE);
  }

  private static void checkFailure(RuntimeException failure, Status.Code expected) {
    var rpc =
        new RegionLookRpc(
            method -> {
              throw failure;
            },
            mock(RegionLookEntities.class));
    StreamObserver<ReadLookEntitiesResponse> observer = mock();
    rpc.readLookEntities(ReadLookEntitiesRequest.getDefaultInstance(), observer);

    var error = ArgumentCaptor.forClass(StatusRuntimeException.class);
    verify(observer).onError(error.capture());
    var status = error.getValue();
    assertThat(status.getStatus().getCode()).isEqualTo(expected);
    var metadata = status.getTrailers();
    assertThat(metadata).isNotNull();
    assertThat(metadata.keys()).containsExactly("grpc-status-details-bin");
    String message = "Entity regional request failed";
    assertThat(StatusProto.fromThrowable(status))
        .isEqualTo(
            com.google.rpc.Status.newBuilder()
                .setCode(expected.value())
                .setMessage(message)
                .addDetails(
                    Any.pack(
                        ErrorDetail.newBuilder()
                            .setCode(expected.name())
                            .setMessage(message)
                            .build()))
                .build());
  }
}
