package unit.net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityGrpcCodec;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredSourceIntakeDigest;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredSourceIntakeReceipt;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredVersionIdentityGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredVersionIdentityReceipt;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredVersionIdentityService;
import net.firedevops.firemud.worldmanagement.v1.AssociateAuthoredWorldVersionRequest;
import net.firedevops.firemud.worldmanagement.v1.AssociateAuthoredWorldVersionResponse;
import org.junit.jupiter.api.Test;

/** Authentication and dispatch proof only; physical owner persistence is separate. */
class WorldAuthoredVersionIdentityGrpcServiceTest {
  private static final Metadata.Key<String> PROVIDER_DETAIL =
      Metadata.Key.of("x-provider-detail", Metadata.ASCII_STRING_MARSHALLER);

  @Test
  void deniesWrongMissingAndOtherNamespacePeersBeforeDecodingOrOwnerAccess() {
    var owner = mock(WorldAuthoredVersionIdentityService.class);
    var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
    var malformed = AssociateAuthoredWorldVersionRequest.getDefaultInstance();
    for (var service :
        List.of("account-service", "world-management-service", "game-session-service")) {
      assertThat(call(grpc, malformed, peer(service, "test")).code)
          .isEqualTo(Status.Code.PERMISSION_DENIED);
    }
    assertThat(call(grpc, malformed, null).code).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(call(grpc, malformed, peer("game-design-service", "other")).code)
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    SessionContext.setContext("123", List.of(), Map.of());
    try {
      assertThat(call(grpc, malformed, peer("game-design-service", "test")).code)
          .isEqualTo(Status.Code.PERMISSION_DENIED);
    } finally {
      SessionContext.clear();
    }
    verifyNoInteractions(owner);
  }

  @Test
  void rejectsUnknownAndInvalidRequestsAndWrongTargetNamespaceWithoutOwnerAccess() {
    var owner = mock(WorldAuthoredVersionIdentityService.class);
    var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
    var wire = WorldAuthoredVersionIdentityGrpcCodec.toRequest(request("test", id(5)));
    var unknown =
        com.google.protobuf.UnknownFieldSet.newBuilder()
            .addField(
                99, com.google.protobuf.UnknownFieldSet.Field.newBuilder().addVarint(1).build())
            .build();
    for (var invalid :
        List.of(
            AssociateAuthoredWorldVersionRequest.getDefaultInstance(),
            wire.toBuilder().setUnknownFields(unknown).build(),
            wire.toBuilder().setGameDesignVersionId(0).build())) {
      assertThat(call(grpc, invalid, peer("game-design-service", "test")).code)
          .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    assertThat(
            call(
                    grpc,
                    WorldAuthoredVersionIdentityGrpcCodec.toRequest(request("other", id(5))),
                    peer("game-design-service", "test"))
                .code)
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(owner);
  }

  @Test
  void dispatchesExactAssociationParametersAndReturnsOriginalCommittedEvidenceOnRetry() {
    var owner = mock(WorldAuthoredVersionIdentityService.class);
    var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
    var original = request("test", id(5));
    var retained = receipt(original);
    var retry = request("test", id(9));
    when(owner.associate(
            "test", id(1), "north-star", id(3), retry.sourceEvidenceDigest(), id(4), 42L, id(9)))
        .thenReturn(retained);
    var response =
        call(
            grpc,
            WorldAuthoredVersionIdentityGrpcCodec.toRequest(retry),
            peer("game-design-service", "test"));
    assertThat(response.code).isEqualTo(Status.Code.OK);
    assertThat(response.completed).isTrue();
    var result = WorldAuthoredVersionIdentityGrpcCodec.fromResponse(retry, response.value);
    assertThat(result.operationId()).isEqualTo(retained.operationId());
    assertThat(result.versionStateEvidence()).isEqualTo(retained.versionStateEvidence());
    assertThat(result.versionStateEvidence().request().readRequestId()).isEqualTo(id(5));
    verify(owner)
        .associate(
            "test", id(1), "north-star", id(3), retry.sourceEvidenceDigest(), id(4), 42L, id(9));
  }

  @Test
  void retainedOnlyModeNeverAssociatesAndReportsAbsenceDistinctly() {
    var owner = mock(WorldAuthoredVersionIdentityService.class);
    var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
    var request = request("test", id(5)).asRetainedOnly();
    when(owner.readRetained(
            "test", id(1), "north-star", id(3), request.sourceEvidenceDigest(), id(4), 42L, id(5)))
        .thenThrow(new WorldAuthoredVersionIdentityService.NotAssociatedException())
        .thenThrow(new IllegalStateException("conflicting identity"))
        .thenReturn(receipt(request));
    var wire = WorldAuthoredVersionIdentityGrpcCodec.toRequest(request);
    var gameDesign = peer("game-design-service", "test");

    assertThat(call(grpc, wire, gameDesign).code).isEqualTo(Status.Code.NOT_FOUND);
    assertThat(call(grpc, wire, gameDesign).code).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(call(grpc, wire, gameDesign).code).isEqualTo(Status.Code.OK);
    assertThat(call(grpc, wire.toBuilder().setAssociationModeValue(99).build(), gameDesign).code)
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    verify(owner, never()).associate(any(), any(), any(), any(), any(), any(), anyLong(), any());
  }

  @Test
  void storageFailureAndOwnerConflictProduceNoSuccessfulEvidence() {
    var owner = mock(WorldAuthoredVersionIdentityService.class);
    var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
    var request = request("test", id(5));
    when(owner.associate(
            "test", id(1), "north-star", id(3), request.sourceEvidenceDigest(), id(4), 42L, id(5)))
        .thenThrow(new org.jooq.exception.DataAccessException("storage unavailable"))
        .thenThrow(new IllegalStateException("conflicting identity"));
    for (var code : List.of(Status.Code.INTERNAL, Status.Code.FAILED_PRECONDITION)) {
      var response =
          call(
              grpc,
              WorldAuthoredVersionIdentityGrpcCodec.toRequest(request),
              peer("game-design-service", "test"));
      assertThat(response.code).isEqualTo(code);
      assertThat(response.value).isNull();
      assertThat(response.completed).isFalse();
    }
  }

  @Test
  void classifiesOnlyRetryableStorageFailuresAsUnavailableWithoutLeakingProviderDetails() {
    var request = request("test", id(5));
    var failures =
        List.of(
            new StorageFailure(
                new org.jooq.exception.DataAccessException(
                    "provider secret", new SQLException("provider secret", "08006")),
                Status.Code.UNAVAILABLE),
            new StorageFailure(
                new org.jooq.exception.DataAccessException(
                    "provider secret", new SQLException("provider secret", "55P03")),
                Status.Code.UNAVAILABLE),
            new StorageFailure(
                new org.jooq.exception.DataAccessException(
                    "provider secret", new SQLException("provider secret", "40P01")),
                Status.Code.UNAVAILABLE),
            new StorageFailure(
                new org.jooq.exception.DataAccessException(
                    "provider secret", new SQLException("provider secret", "23505")),
                Status.Code.INTERNAL),
            new StorageFailure(
                new org.jooq.exception.DataAccessException(
                    "provider secret", new SQLException("provider secret", "42P01")),
                Status.Code.INTERNAL),
            new StorageFailure(
                new org.jooq.exception.DataAccessException("provider secret"),
                Status.Code.INTERNAL),
            new StorageFailure(
                new org.springframework.dao.DataAccessException("provider secret") {},
                Status.Code.INTERNAL),
            new StorageFailure(
                new org.springframework.dao.DataAccessResourceFailureException("provider secret"),
                Status.Code.UNAVAILABLE),
            new StorageFailure(
                new org.springframework.dao.TransientDataAccessException("provider secret") {},
                Status.Code.UNAVAILABLE));

    for (var failure : failures) {
      var owner = mock(WorldAuthoredVersionIdentityService.class);
      var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
      when(owner.associate(
              "test",
              id(1),
              "north-star",
              id(3),
              request.sourceEvidenceDigest(),
              id(4),
              42L,
              id(5)))
          .thenThrow(failure.exception());

      var response =
          call(
              grpc,
              WorldAuthoredVersionIdentityGrpcCodec.toRequest(request),
              peer("game-design-service", "test"));

      assertThat(response.code).isEqualTo(failure.expectedCode());
      assertThat(response.description)
          .isEqualTo(
              failure.expectedCode() == Status.Code.UNAVAILABLE
                  ? "World Version association storage unavailable"
                  : "World Version association storage failed");
      assertThat(response.description).doesNotContain("provider secret");
      assertThat(response.trailersPresent).isFalse();
      assertThat(response.value).isNull();
      assertThat(response.completed).isFalse();
    }
  }

  @Test
  void exposesOnlyRetryableTransportCodesWithSafeLocalDescriptions() {
    var request = request("test", id(5));
    for (var code : List.of(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)) {
      var owner = mock(WorldAuthoredVersionIdentityService.class);
      var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
      var providerTrailers = new Metadata();
      providerTrailers.put(PROVIDER_DETAIL, "provider secret trailer");
      StatusRuntimeException failure =
          Status.fromCode(code)
              .withDescription("provider secret description")
              .asRuntimeException(providerTrailers);
      when(owner.associate(
              "test",
              id(1),
              "north-star",
              id(3),
              request.sourceEvidenceDigest(),
              id(4),
              42L,
              id(5)))
          .thenThrow(failure);

      var response =
          call(
              grpc,
              WorldAuthoredVersionIdentityGrpcCodec.toRequest(request),
              peer("game-design-service", "test"));

      assertThat(response.code).isEqualTo(code);
      assertThat(response.description)
          .isEqualTo(
              code == Status.Code.UNAVAILABLE
                  ? "Game Design Version state is temporarily unavailable"
                  : "Game Design Version state read timed out");
      assertThat(response.description).doesNotContain("provider secret");
      assertThat(response.trailersPresent).isFalse();
      assertThat(response.value).isNull();
      assertThat(response.completed).isFalse();
    }

    var owner = mock(WorldAuthoredVersionIdentityService.class);
    var grpc = new WorldAuthoredVersionIdentityGrpcService(owner, "test");
    var providerTrailers = new Metadata();
    providerTrailers.put(PROVIDER_DETAIL, "provider secret trailer");
    when(owner.associate(
            "test", id(1), "north-star", id(3), request.sourceEvidenceDigest(), id(4), 42L, id(5)))
        .thenThrow(
            Status.INTERNAL
                .withDescription("provider secret description")
                .asRuntimeException(providerTrailers));

    var response =
        call(
            grpc,
            WorldAuthoredVersionIdentityGrpcCodec.toRequest(request),
            peer("game-design-service", "test"));

    assertThat(response.code).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(response.description)
        .isEqualTo("World Version association has no exact committed proof");
    assertThat(response.description).doesNotContain("provider secret");
    assertThat(response.trailersPresent).isFalse();
    assertThat(response.value).isNull();
    assertThat(response.completed).isFalse();
  }

  private static WorldAuthoredVersionIdentityEvidence.Request request(String namespace, UUID read) {
    var source = source(namespace);
    return new WorldAuthoredVersionIdentityEvidence.Request(
        1, namespace, id(1), "north-star", id(3), source.evidenceDigest(), id(4), 42L, read);
  }

  private static WorldAuthoredVersionIdentityReceipt receipt(
      WorldAuthoredVersionIdentityEvidence.Request request) {
    var source = source(request.targetNamespace());
    var requestDigest = WorldAuthoredSourceIntakeDigest.requestDigest("test", id(6), source);
    var intake =
        new WorldAuthoredSourceIntakeReceipt(
            1,
            "test",
            id(6),
            id(7),
            id(1),
            "north-star",
            id(3),
            source.evidenceDigest(),
            requestDigest,
            WorldAuthoredSourceIntakeDigest.receiptDigest(
                "test", id(7), requestDigest, source, 900L),
            900L,
            source);
    var version =
        AuthoredWorldVersionStateEvidence.create(
            request.versionReadRequest(),
            source,
            id(4),
            VersionLifecycleState.VERSION_LIFECYCLE_STATE_DRAFT,
            1L);
    return new WorldAuthoredVersionIdentityReceipt(1, id(8), 901L, intake, version);
  }

  private static AuthoredWorldSourceEvidence source(String namespace) {
    var digest =
        AuthoredWorldSourceDigest.requestDigest(
            namespace, id(2), id(1), "north-star", "north-star", "North Star");
    return new AuthoredWorldSourceEvidence(
        1,
        namespace,
        id(2),
        id(3),
        digest,
        id(1),
        "north-star",
        "north-star",
        "North Star",
        42L,
        "game-tenant-42",
        "NEW_GAME_ROW",
        AuthoredWorldSourceDigest.evidenceDigest(
            namespace,
            id(2),
            id(3),
            digest,
            id(1),
            "north-star",
            "north-star",
            "North Star",
            42L,
            "game-tenant-42",
            "NEW_GAME_ROW"));
  }

  private static UUID id(int suffix) {
    return UUID.fromString("11111111-1111-4111-8111-" + String.format("%012d", suffix));
  }

  private record StorageFailure(RuntimeException exception, Status.Code expectedCode) {}

  private static GrpcPeerIdentity peer(String service, String namespace) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service);
  }

  private static Collector call(
      WorldAuthoredVersionIdentityGrpcService grpc,
      AssociateAuthoredWorldVersionRequest wire,
      GrpcPeerIdentity peer) {
    var context = Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
    var previous = context.attach();
    var result = new Collector();
    try {
      grpc.associateAuthoredWorldVersion(wire, result);
    } finally {
      context.detach(previous);
    }
    return result;
  }

  private static final class Collector
      implements StreamObserver<AssociateAuthoredWorldVersionResponse> {
    private AssociateAuthoredWorldVersionResponse value;
    private Status.Code code = Status.Code.OK;
    private String description;
    private boolean trailersPresent;
    private boolean completed;

    @Override
    public void onNext(AssociateAuthoredWorldVersionResponse response) {
      value = response;
    }

    @Override
    public void onError(Throwable failure) {
      Status status = Status.fromThrowable(failure);
      code = status.getCode();
      description = status.getDescription();
      if (failure instanceof StatusRuntimeException statusFailure) {
        trailersPresent = statusFailure.getTrailers() != null;
      }
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
