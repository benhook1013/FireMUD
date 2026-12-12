package net.firedevops.firemud.common.account.capacity;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionRequest;
import net.firedevops.firemud.account.v1.CommitTenantCapacityAdmissionResponse;
import net.firedevops.firemud.account.v1.TenantCapacityAdmissionAttempt;
import net.firedevops.firemud.account.v1.TenantCapacityAdmissionCommitment;
import net.firedevops.firemud.account.v1.TenantCapacityAdmissionRefusal;
import net.firedevops.firemud.account.v1.TenantCapacityPlayerContext;
import net.firedevops.firemud.account.v1.TenantCapacityShape;
import net.firedevops.firemud.account.v1.TenantCapacityWorldContext;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Evidence;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Identity;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Operation;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.OwnerContext;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.PlayerContext;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Shape;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.WorldContext;
import net.firedevops.firemud.shared.v1.ErrorDetail;

/** Strict bounded content mapping. TLS identity and source authority are never codec inputs. */
public final class TenantCapacityAdmissionGrpcCodec {
  public static final int MAX_REQUEST_WIRE_BYTES = 288 * 1024;
  public static final int MAX_RESPONSE_WIRE_BYTES = 4096;
  public static final long CALL_DEADLINE_SECONDS = 5;

  private static final String FAILURE_MESSAGE = "Tenant capacity commitment did not complete";

  private TenantCapacityAdmissionGrpcCodec() {}

  public enum Failure {
    INVALID_ARGUMENT(Status.Code.INVALID_ARGUMENT),
    AUTH_UNAVAILABLE(Status.Code.UNAUTHENTICATED),
    PERMISSION_DENIED(Status.Code.PERMISSION_DENIED),
    IDEMPOTENCY_CONFLICT(Status.Code.ALREADY_EXISTS),
    CAPACITY_ADMISSION_STALE(Status.Code.UNAVAILABLE),
    ENTITLEMENT_UNAVAILABLE(Status.Code.UNAVAILABLE),
    TENANT_BILLING_BLOCKED(Status.Code.RESOURCE_EXHAUSTED),
    CAPACITY_QUOTA_EXCEEDED(Status.Code.RESOURCE_EXHAUSTED),
    CAPACITY_EVALUATION_EXPIRED(Status.Code.FAILED_PRECONDITION),
    INTERNAL(Status.Code.INTERNAL);

    private final Status.Code code;

    Failure(Status.Code code) {
      this.code = code;
    }

    public boolean isDomainRefusal() {
      return this == TENANT_BILLING_BLOCKED || supportsDurableDenial();
    }

    public boolean supportsDurableDenial() {
      return this == CAPACITY_QUOTA_EXCEEDED || this == CAPACITY_EVALUATION_EXPIRED;
    }

    public StatusRuntimeException toStatusException() {
      return toStatusException(code);
    }

    public StatusRuntimeException toStatusException(Status.Code status) {
      if (!matches(status)) throw invalid();
      return StatusProto.toStatusRuntimeException(
          com.google.rpc.Status.newBuilder()
              .setCode(status.value())
              .setMessage(FAILURE_MESSAGE)
              .addDetails(Any.pack(detail()))
              .build());
    }

    private ErrorDetail detail() {
      return ErrorDetail.newBuilder().setCode(name()).setMessage(FAILURE_MESSAGE).build();
    }

    private boolean matches(Status.Code status) {
      return !isDomainRefusal()
          && (status == code
              || (this == ENTITLEMENT_UNAVAILABLE && status == Status.Code.FAILED_PRECONDITION));
    }
  }

  /** Request-bound refusal content. A missing durable decision supplies no settlement proof. */
  public record Refusal(Failure code, UUID durableDenialId) {
    public Refusal {
      if (code == null || !code.isDomainRefusal()) throw invalid();
      if (code.supportsDurableDenial() && durableDenialId == null) throw invalid();
      if (durableDenialId != null) {
        if (!code.supportsDurableDenial()) throw invalid();
        TenantCapacityAdmission.uuid(durableDenialId);
      }
    }
  }

  /** Preserve the transport outcome. Accept semantic details only in the closed owner format. */
  public static StatusRuntimeException validateFailure(StatusRuntimeException failure) {
    try {
      var status = StatusProto.fromThrowable(failure);
      if (status == null || status.getDetailsCount() == 0) return failure;
      if (status.getDetailsCount() == 1 && status.getSerializedSize() <= MAX_RESPONSE_WIRE_BYTES) {
        var detail = status.getDetails(0).unpack(ErrorDetail.class);
        var error = Failure.valueOf(detail.getCode());
        if (error.matches(failure.getStatus().getCode()) && error.detail().equals(detail))
          return failure;
      }
    } catch (InvalidProtocolBufferException | IllegalArgumentException invalidDetail) {
      // A malformed detail supplies no owner decision or execution proof.
    }
    return failure.getStatus().asRuntimeException();
  }

  public static CommitTenantCapacityAdmissionRequest toRequest(Request value) {
    value.requireStructurallyValid();
    var attempt =
        TenantCapacityAdmissionAttempt.newBuilder()
            .addTenantId(value.identity().tenantId().toString())
            .addRequestId(value.identity().requestId().toString())
            .addAdmissionId(value.identity().admissionId().toString())
            .addAdmissionAttemptId(value.admissionAttemptId().toString())
            .addCapacityRearmFence(value.capacityRearmFence())
            .addTargetNamespace(value.targetNamespace())
            .addOperation(value.operation().name())
            .addPriorShape(shape(value.priorShape()))
            .addRequestedShape(shape(value.requestedShape()))
            .addCanonicalAccountEvidence(ByteString.copyFrom(value.evidence().canonicalBytes()))
            .addMutationDigest(value.mutationDigest());
    if (value.context() instanceof PlayerContext player) attempt.addPlayerContext(player(player));
    else attempt.addWorldContext(world((WorldContext) value.context()));
    var wire =
        CommitTenantCapacityAdmissionRequest.newBuilder()
            .addAttempt(attempt)
            .setCapacityDelta(value.capacityDelta())
            .build();
    clean(wire, MAX_REQUEST_WIRE_BYTES);
    return wire;
  }

  public static Request parseRequest(CommitTenantCapacityAdmissionRequest wire) {
    clean(wire, MAX_REQUEST_WIRE_BYTES);
    if (!wire.hasCapacityDelta() || wire.getCapacityDelta() < 0) throw invalid();
    var attempt = one(wire.getAttemptList());
    clean(attempt, MAX_REQUEST_WIRE_BYTES);
    OwnerContext context;
    if (attempt.getPlayerContextCount() == 1 && attempt.getWorldContextCount() == 0)
      context = player(one(attempt.getPlayerContextList()));
    else if (attempt.getWorldContextCount() == 1 && attempt.getPlayerContextCount() == 0)
      context = world(one(attempt.getWorldContextList()));
    else throw invalid();
    var request =
        new Request(
            new Identity(
                uuid(one(attempt.getTenantIdList())),
                uuid(one(attempt.getRequestIdList())),
                uuid(one(attempt.getAdmissionIdList()))),
            uuid(one(attempt.getAdmissionAttemptIdList())),
            one(attempt.getCapacityRearmFenceList()),
            one(attempt.getTargetNamespaceList()),
            context,
            Operation.valueOf(one(attempt.getOperationList())),
            shape(one(attempt.getPriorShapeList())),
            shape(one(attempt.getRequestedShapeList())),
            Evidence.parse(
                one(attempt.getCanonicalAccountEvidenceList()).toByteArray(), context.owner()),
            wire.getCapacityDelta(),
            one(attempt.getMutationDigestList()));
    request.requireStructurallyValid();
    return request;
  }

  public static CommitTenantCapacityAdmissionResponse toResponse(Request request, Result result) {
    result.requireBinding(request);
    var wire =
        CommitTenantCapacityAdmissionResponse.newBuilder()
            .addCommitment(
                TenantCapacityAdmissionCommitment.newBuilder()
                    .addTenantId(result.identity().tenantId().toString())
                    .addRequestId(result.identity().requestId().toString())
                    .addAdmissionId(result.identity().admissionId().toString())
                    .addAdmissionAttemptId(result.admissionAttemptId().toString())
                    .addCapacityRearmFence(result.capacityRearmFence())
                    .addMutationDigest(result.mutationDigest())
                    .addReservationId(result.reservationId().toString())
                    .addReservationFence(result.reservationFence())
                    .addExpiresAt(result.expiresAt().toString())
                    .addState(result.state().name())
                    .addSnapshotIdentity(result.snapshotIdentity())
                    .addEvaluationIdentity(result.evaluationIdentity()))
            .build();
    clean(wire, MAX_RESPONSE_WIRE_BYTES);
    return wire;
  }

  public static Result requireResponse(
      Request request, CommitTenantCapacityAdmissionResponse wire) {
    clean(wire, MAX_RESPONSE_WIRE_BYTES);
    if (wire.getRefusalCount() != 0) throw invalid();
    var result = one(wire.getCommitmentList());
    clean(result, MAX_RESPONSE_WIRE_BYTES);
    String expires = one(result.getExpiresAtList());
    Instant instant;
    try {
      instant = Instant.parse(expires);
    } catch (java.time.format.DateTimeParseException malformed) {
      throw invalid();
    }
    if (!instant.toString().equals(expires)) throw invalid();
    var parsed =
        new Result(
            new Identity(
                uuid(one(result.getTenantIdList())),
                uuid(one(result.getRequestIdList())),
                uuid(one(result.getAdmissionIdList()))),
            uuid(one(result.getAdmissionAttemptIdList())),
            one(result.getCapacityRearmFenceList()),
            one(result.getMutationDigestList()),
            uuid(one(result.getReservationIdList())),
            one(result.getReservationFenceList()),
            instant,
            State.valueOf(one(result.getStateList())),
            one(result.getSnapshotIdentityList()),
            one(result.getEvaluationIdentityList()));
    parsed.requireBinding(request);
    return parsed;
  }

  public static CommitTenantCapacityAdmissionResponse toRefusal(Request request, Failure failure) {
    return toRefusal(request, failure, null);
  }

  public static CommitTenantCapacityAdmissionResponse toRefusal(
      Request request, Failure failure, UUID durableDenialId) {
    request.requireStructurallyValid();
    var refusal = new Refusal(failure, durableDenialId);
    requireRefusalAuthority(request, refusal);
    var exact =
        TenantCapacityAdmissionRefusal.newBuilder()
            .addTenantId(request.identity().tenantId().toString())
            .addRequestId(request.identity().requestId().toString())
            .addAdmissionId(request.identity().admissionId().toString())
            .addAdmissionAttemptId(request.admissionAttemptId().toString())
            .addCapacityRearmFence(request.capacityRearmFence())
            .addMutationDigest(request.mutationDigest())
            .addSnapshotIdentity(request.evidence().snapshotIdentity())
            .addEvaluationIdentity(request.evidence().evaluationIdentity())
            .addCode(TenantCapacityAdmissionRefusal.Code.valueOf(refusal.code().name()));
    if (refusal.durableDenialId() != null)
      exact.addDurableDenialId(refusal.durableDenialId().toString());
    var wire = CommitTenantCapacityAdmissionResponse.newBuilder().addRefusal(exact).build();
    clean(wire, MAX_RESPONSE_WIRE_BYTES);
    return wire;
  }

  /** Returns empty for the commitment envelope, which callers then verify with requireResponse. */
  public static Optional<Failure> readRefusal(
      Request request, CommitTenantCapacityAdmissionResponse wire) {
    return readRefusalDetails(request, wire).map(Refusal::code);
  }

  /** Decodes the exact refusal, including the optional durable Account decision. */
  public static Optional<Refusal> readRefusalDetails(
      Request request, CommitTenantCapacityAdmissionResponse wire) {
    clean(wire, MAX_RESPONSE_WIRE_BYTES);
    if (wire.getRefusalCount() == 0) {
      clean(one(wire.getCommitmentList()), MAX_RESPONSE_WIRE_BYTES);
      return Optional.empty();
    }
    if (wire.getCommitmentCount() != 0) throw invalid();
    var refusal = one(wire.getRefusalList());
    clean(refusal, MAX_RESPONSE_WIRE_BYTES);
    request.requireStructurallyValid();
    if (!request.identity().tenantId().toString().equals(one(refusal.getTenantIdList()))
        || !request.identity().requestId().toString().equals(one(refusal.getRequestIdList()))
        || !request.identity().admissionId().toString().equals(one(refusal.getAdmissionIdList()))
        || !request.admissionAttemptId().toString().equals(one(refusal.getAdmissionAttemptIdList()))
        || request.capacityRearmFence() != one(refusal.getCapacityRearmFenceList())
        || !request.mutationDigest().equals(one(refusal.getMutationDigestList()))
        || !request.evidence().snapshotIdentity().equals(one(refusal.getSnapshotIdentityList()))
        || !request
            .evidence()
            .evaluationIdentity()
            .equals(one(refusal.getEvaluationIdentityList()))) throw invalid();
    Failure code =
        switch (one(refusal.getCodeList())) {
          case TENANT_BILLING_BLOCKED -> Failure.TENANT_BILLING_BLOCKED;
          case CAPACITY_QUOTA_EXCEEDED -> Failure.CAPACITY_QUOTA_EXCEEDED;
          case CAPACITY_EVALUATION_EXPIRED -> Failure.CAPACITY_EVALUATION_EXPIRED;
          default -> throw invalid();
        };
    UUID durableDenialId =
        refusal.getDurableDenialIdCount() == 0 ? null : uuid(one(refusal.getDurableDenialIdList()));
    var result = new Refusal(code, durableDenialId);
    requireRefusalAuthority(request, result);
    return Optional.of(result);
  }

  private static void requireRefusalAuthority(Request request, Refusal refusal) {
    if (request.capacityRearmFence() != 1) throw invalid();
    if (refusal.code() == Failure.TENANT_BILLING_BLOCKED
        && (request.evidence().permitsCreation()
            || request.operation() != Operation.CAPACITY_CREATING)) throw invalid();
    if (refusal.code().supportsDurableDenial()
        && (!request.evidence().permitsCreation()
            || request.operation() != Operation.CAPACITY_CREATING)) throw invalid();
  }

  private static TenantCapacityShape shape(Shape value) {
    return TenantCapacityShape.newBuilder()
        .addActiveSessions(value.activeSessions())
        .addConcurrentGameInstances(value.concurrentGameInstances())
        .addStorageBytes(value.storageBytes())
        .build();
  }

  private static Shape shape(TenantCapacityShape wire) {
    clean(wire, 128);
    return new Shape(
        one(wire.getActiveSessionsList()),
        one(wire.getConcurrentGameInstancesList()),
        one(wire.getStorageBytesList()));
  }

  private static TenantCapacityPlayerContext player(PlayerContext player) {
    return TenantCapacityPlayerContext.newBuilder()
        .addAccountId(player.accountId().toString())
        .addTenantId(player.tenantId().toString())
        .addPlayableStateNamespaceId(player.playableStateNamespaceId().toString())
        .addGameInstanceId(player.gameInstanceId().toString())
        .addCharacterId(player.characterId().toString())
        .addSessionId(player.sessionId().toString())
        .addRealmId(player.realmId().toString())
        .addRequestId(player.requestId().toString())
        .addPlayableStateScope(player.playableStateScope())
        .build();
  }

  private static PlayerContext player(TenantCapacityPlayerContext wire) {
    clean(wire, 1024);
    return new PlayerContext(
        uuid(one(wire.getAccountIdList())),
        uuid(one(wire.getTenantIdList())),
        uuid(one(wire.getPlayableStateNamespaceIdList())),
        uuid(one(wire.getGameInstanceIdList())),
        uuid(one(wire.getCharacterIdList())),
        uuid(one(wire.getSessionIdList())),
        uuid(one(wire.getRealmIdList())),
        uuid(one(wire.getRequestIdList())),
        one(wire.getPlayableStateScopeList()));
  }

  private static TenantCapacityWorldContext world(WorldContext value) {
    return TenantCapacityWorldContext.newBuilder()
        .addTenantId(value.tenantId().toString())
        .addOperationId(value.operationId().toString())
        .addLifecycleId(value.lifecycleId().toString())
        .addGameInstanceId(value.gameInstanceId().toString())
        .addOwnerId(value.ownerId().toString())
        .addOwnerFence(value.ownerFence())
        .build();
  }

  private static WorldContext world(TenantCapacityWorldContext wire) {
    clean(wire, 1024);
    return new WorldContext(
        uuid(one(wire.getTenantIdList())),
        uuid(one(wire.getOperationIdList())),
        uuid(one(wire.getLifecycleIdList())),
        uuid(one(wire.getGameInstanceIdList())),
        uuid(one(wire.getOwnerIdList())),
        one(wire.getOwnerFenceList()));
  }

  private static UUID uuid(String raw) {
    UUID parsed = UUID.fromString(raw);
    if (!parsed.toString().equals(raw)) throw invalid();
    return TenantCapacityAdmission.uuid(parsed);
  }

  private static <T> T one(List<T> values) {
    if (values.size() != 1) throw invalid();
    return values.getFirst();
  }

  private static void clean(Message message, int maximum) {
    if (message == null
        || message.getSerializedSize() > maximum
        || !message.getUnknownFields().asMap().isEmpty()) throw invalid();
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact bounded capacity protobuf required");
  }
}
