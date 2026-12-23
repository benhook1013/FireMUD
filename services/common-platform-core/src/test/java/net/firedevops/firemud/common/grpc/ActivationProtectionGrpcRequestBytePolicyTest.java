package net.firedevops.firemud.common.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionAcquisitionServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AcquireOriginalStartSessionActivationProtectionRequest;
import net.firedevops.firemud.account.v1.AcquireOriginalStartSessionActivationProtectionResponse;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionActivationProtectionRequest;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionActivationProtectionResponse;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementGrpcCodec;
import org.junit.jupiter.api.Test;

/** Raw transport admission only; neither owner authority nor a listener is established. */
class ActivationProtectionGrpcRequestBytePolicyTest {
  private static final int ORDINARY = GrpcRequestBytePolicy.ORDINARY_MAXIMUM_BYTES;
  private static final int ACQUIRE =
      AccountStartSessionActivationProtectionAcquisitionGrpcCodec.MAX_REQUEST_WIRE_BYTES;
  private static final int SETTLE =
      AccountStartSessionActivationProtectionSettlementGrpcCodec.MAX_REQUEST_WIRE_BYTES;
  private static final MethodDescriptor<
          AcquireOriginalStartSessionActivationProtectionRequest,
          AcquireOriginalStartSessionActivationProtectionResponse>
      ACQUISITION_METHOD =
          AccountStartSessionActivationProtectionAcquisitionServiceGrpc
              .getAcquireOriginalStartSessionActivationProtectionMethod();
  private static final MethodDescriptor<
          SettleOriginalStartSessionActivationProtectionRequest,
          SettleOriginalStartSessionActivationProtectionResponse>
      SETTLEMENT_METHOD =
          AccountStartSessionActivationProtectionSettlementServiceGrpc
              .getSettleOriginalStartSessionActivationProtectionMethod();

  private final GrpcRequestBytePolicy policy =
      GrpcRequestBytePolicy.accountStartSessionActivationProtection();
  private final AtomicInteger acquisitions = new AtomicInteger();
  private final AtomicInteger settlements = new AtomicInteger();

  @Test
  void requiresBothExactGeneratedDescriptors() {
    assertThat(ACQUIRE).isEqualTo(65 * 1024 * 1024);
    assertThat(SETTLE).isEqualTo(512);
    assertThat(policy.transportMaximumBytes()).isEqualTo(ACQUIRE);
    var acquisition = acquisition(ACQUISITION_METHOD);
    var settlement = settlement(SETTLEMENT_METHOD);
    policy.requireRegistered(List.of(acquisition, settlement));
    assertThatThrownBy(() -> policy.requireRegistered(List.of(acquisition)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> policy.requireRegistered(List.of(settlement)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            policy.requireRegistered(
                List.of(acquisition, settlement(SETTLEMENT_METHOD.toBuilder().build()))))
        .isInstanceOf(IllegalStateException.class);
    assertThat(GrpcRequestBytePolicy.ordinary().transportMaximumBytes()).isEqualTo(ORDINARY);
  }

  @Test
  void admitsExactAcquisitionAboveOrdinaryLimitAndSettlementAtItsOwnLimit() {
    var acquire =
        AcquireOriginalStartSessionActivationProtectionRequest.newBuilder()
            .addWorldPreparingEvidence(ByteString.copyFrom(new byte[ORDINARY]))
            .build();
    assertThat(acquire.getSerializedSize()).isGreaterThan(ORDINARY).isLessThan(ACQUIRE);
    assertThat(deliver(acquisition(ACQUISITION_METHOD), acquire.toByteArray()).getCode())
        .isEqualTo(Status.Code.OK);
    assertThat(acquisitions).hasValue(1);

    // Transport-valid protobuf only: the owner codec still rejects invalid domain selectors.
    var settle =
        SettleOriginalStartSessionActivationProtectionRequest.newBuilder()
            .addTargetNamespace("a".repeat(SETTLE - 3))
            .build();
    assertThat(settle.getSerializedSize()).isEqualTo(SETTLE);
    assertThat(deliver(settlement(SETTLEMENT_METHOD), settle.toByteArray()).getCode())
        .isEqualTo(Status.Code.OK);
    assertThat(settlements).hasValue(1);
  }

  @Test
  void oversizedMalformedPayloadsStopBeforeGeneratedProtoParserOrOwner() {
    var tooLarge = new MalformedStream(ACQUIRE + 1);
    assertThat(deliver(acquisition(ACQUISITION_METHOD), tooLarge).getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(tooLarge.consumed).isEqualTo(ACQUIRE + 1);
    var tooLargeSettlement = new MalformedStream(SETTLE + 1);
    assertThat(deliver(settlement(SETTLEMENT_METHOD), tooLargeSettlement).getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(tooLargeSettlement.consumed).isEqualTo(SETTLE + 1);
    assertThat(acquisitions).hasValue(0);
    assertThat(settlements).hasValue(0);
  }

  @Test
  void unrelatedAndSameNameNonidenticalDescriptorsKeepOrdinaryLimit() {
    var parses = new AtomicInteger();
    var future =
        MethodDescriptor.<byte[], byte[]>newBuilder()
            .setFullMethodName("test.Unknown/Future")
            .setType(MethodDescriptor.MethodType.UNARY)
            .setRequestMarshaller(BoundedGrpcRequestMarshallerTest.parser(parses))
            .setResponseMarshaller(BoundedGrpcRequestMarshallerTest.parser(new AtomicInteger()))
            .build();
    var generic = service(future, new AtomicInteger(), new byte[0]);
    assertThat(deliver(generic, new MalformedStream(ORDINARY + 1)).getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(parses).hasValue(0);
    assertThat(
            deliver(
                    acquisition(ACQUISITION_METHOD.toBuilder().build()),
                    new MalformedStream(ORDINARY + 1))
                .getCode())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(acquisitions).hasValue(0);
  }

  private ServerServiceDefinition acquisition(
      MethodDescriptor<
              AcquireOriginalStartSessionActivationProtectionRequest,
              AcquireOriginalStartSessionActivationProtectionResponse>
          method) {
    return service(
        method,
        acquisitions,
        AcquireOriginalStartSessionActivationProtectionResponse.getDefaultInstance());
  }

  private ServerServiceDefinition settlement(
      MethodDescriptor<
              SettleOriginalStartSessionActivationProtectionRequest,
              SettleOriginalStartSessionActivationProtectionResponse>
          method) {
    return service(
        method,
        settlements,
        SettleOriginalStartSessionActivationProtectionResponse.getDefaultInstance());
  }

  private static <Q, R> ServerServiceDefinition service(
      MethodDescriptor<Q, R> method, AtomicInteger dispatched, R response) {
    return ServerServiceDefinition.builder(
            MethodDescriptor.extractFullServiceName(method.getFullMethodName()))
        .addMethod(
            method,
            ServerCalls.asyncUnaryCall((request, observer) -> {
              dispatched.incrementAndGet();
              observer.onNext(response);
              observer.onCompleted();
            }))
        .build();
  }

  private Status deliver(ServerServiceDefinition service, byte[] bytes) {
    return deliver(service, new ByteArrayInputStream(bytes));
  }

  @SuppressWarnings("unchecked")
  private Status deliver(ServerServiceDefinition service, InputStream stream) {
    var guarded = policy.guard(service, policy.transportMaximumBytes());
    var method =
        (ServerMethodDefinition<InputStream, InputStream>) guarded.getMethods().iterator().next();
    var call = new RecordingCall(method.getMethodDescriptor());
    var listener = method.getServerCallHandler().startCall(call, new Metadata());
    listener.onMessage(call.getMethodDescriptor().parseRequest(stream));
    listener.onHalfClose();
    assertThat(call.closed).isNotNull();
    return call.closed;
  }

  private static final class RecordingCall extends ServerCall<InputStream, InputStream> {
    private final MethodDescriptor<InputStream, InputStream> method;
    private Status closed;

    private RecordingCall(MethodDescriptor<InputStream, InputStream> method) {
      this.method = method;
    }

    @Override
    public void request(int count) {}

    @Override
    public void sendHeaders(Metadata headers) {}

    @Override
    public void sendMessage(InputStream message) {}

    @Override
    public void close(Status status, Metadata trailers) {
      closed = status;
    }

    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public MethodDescriptor<InputStream, InputStream> getMethodDescriptor() {
      return method;
    }
  }

  /** Finite unknown-length invalid protobuf, without allocating a second full-size payload. */
  private static final class MalformedStream extends InputStream {
    private final int size;
    private int consumed;

    private MalformedStream(int size) {
      this.size = size;
    }

    @Override
    public int read() {
      if (consumed == size) return -1;
      consumed++;
      return 255;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) {
      if (length == 0) return 0;
      if (consumed == size) return -1;
      int count = Math.min(length, size - consumed);
      Arrays.fill(bytes, offset, offset + count, (byte) 255);
      consumed += count;
      return count;
    }
  }
}
