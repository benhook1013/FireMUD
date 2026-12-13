package unit.net.firedevops.firemud.entitymanagement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Map;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.entitymanagement.service.impl.RunOwnedFixtureLookEntityGrpcService;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundResponse;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

class RunOwnedFixtureLookEntityGrpcServiceTest {
  private final DSLContext dsl = mock(DSLContext.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final RunOwnedFixtureLookEntityGrpcService service =
      new RunOwnedFixtureLookEntityGrpcService(
          dsl,
          transactions,
          new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "true"),
          "test",
          "fixture-run",
          "fixture-compose",
          "unused-capability",
          "unused-receipt");

  @Test
  void expectedWorkloadReachesOrdinaryRequestHandling() {
    var request = mock(ReadRunOwnedFixtureGroundRequest.class);
    var requestHandling = new IllegalStateException("unit request handling witness");
    when(request.getRoom()).thenThrow(requestHandling);

    assertThatThrownBy(() ->
            runAs(
                "game-logic-service",
                "test",
                () -> service.readRunOwnedFixtureGround(request, new Result())))
        .isSameAs(requestHandling);
    verifyNoInteractions(dsl, transactions);
  }

  @Test
  void absentPeerStopsBeforeReadingRequest() {
    assertRefused(Context.ROOT, Status.Code.UNAUTHENTICATED);
  }

  @Test
  void otherWorkloadOrNamespaceStopsBeforeReadingRequest() {
    runAs(
        "world-management-service",
        "test",
        () -> assertRefused(Context.current(), Status.Code.PERMISSION_DENIED));
    runAs(
        "game-logic-service",
        "other",
        () -> assertRefused(Context.current(), Status.Code.PERMISSION_DENIED));
  }

  @Test
  void ambientCallerStopsBeforeReadingRequest() {
    SessionContext.setContext("unit-account", List.of(), Map.of());
    try {
      runAs(
          "game-logic-service",
          "test",
          () -> assertRefused(Context.current(), Status.Code.PERMISSION_DENIED));
    } finally {
      SessionContext.clear();
    }
  }

  private void assertRefused(Context context, Status.Code expected) {
    var request = mock(ReadRunOwnedFixtureGroundRequest.class);
    var result = new Result();
    context.run(() -> service.readRunOwnedFixtureGround(request, result));
    assertThat(result.failure).isEqualTo(expected);
    verifyNoInteractions(request, dsl, transactions);
  }

  private static void runAs(String workload, String namespace, Runnable action) {
    Context.ROOT
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            new GrpcPeerIdentity(
                "spiffe://firemud/ns/" + namespace + "/sa/" + workload, namespace, workload))
        .run(action);
  }

  private static final class Result implements StreamObserver<ReadRunOwnedFixtureGroundResponse> {
    private Status.Code failure;

    @Override
    public void onNext(ReadRunOwnedFixtureGroundResponse response) {
      throw new AssertionError("unexpected fixture result");
    }

    @Override
    public void onError(Throwable error) {
      failure = Status.fromThrowable(error).getCode();
    }

    @Override
    public void onCompleted() {
      throw new AssertionError("unexpected fixture completion");
    }
  }
}
