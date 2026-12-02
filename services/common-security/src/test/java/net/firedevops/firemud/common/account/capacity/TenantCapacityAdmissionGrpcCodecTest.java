package net.firedevops.firemud.common.account.capacity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.Any;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.junit.jupiter.api.Test;

class TenantCapacityAdmissionGrpcCodecTest {
  @Test
  void expiredEvaluationCarriesTheExactDurableDenial() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var decisionId = UUID.randomUUID();
    var code = Failure.CAPACITY_EVALUATION_EXPIRED;
    var response = TenantCapacityAdmissionGrpcCodec.toRefusal(request, code, decisionId);

    assertThat(TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response))
        .contains(new Refusal(code, decisionId));
    assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.toRefusal(request, code))
        .isInstanceOf(IllegalArgumentException.class);

    var commitment = TenantCapacityAdmissionGrpcCodec.toResponse(request, result(request));
    for (var invalid :
        List.of(
            response.toBuilder().addCommitment(commitment.getCommitment(0)).build(),
            response.toBuilder().addRefusal(response.getRefusal(0)).build(),
            response.toBuilder()
                .setRefusal(0, response.getRefusal(0).toBuilder().clearDurableDenialId())
                .build())) {
      assertThatThrownBy(
              () -> TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, invalid))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.requireResponse(request, invalid))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void onlyCanonicalFailureDetailsSurviveWithoutChangingTransportStatus() {
    var domainCodes =
        java.util.Set.of(
            Failure.TENANT_BILLING_BLOCKED,
            Failure.CAPACITY_QUOTA_EXCEEDED,
            Failure.CAPACITY_EVALUATION_EXPIRED);
    for (var failure : Failure.values()) {
      assertThat(failure.isDomainRefusal()).isEqualTo(domainCodes.contains(failure));
      if (domainCodes.contains(failure)) {
        assertThatThrownBy(failure::toStatusException).isInstanceOf(IllegalArgumentException.class);
        var status =
            failure == Failure.CAPACITY_EVALUATION_EXPIRED
                ? Status.Code.FAILED_PRECONDITION
                : Status.Code.RESOURCE_EXHAUSTED;
        var oldTransport =
            StatusProto.toStatusRuntimeException(
                com.google.rpc.Status.newBuilder()
                    .setCode(status.value())
                    .setMessage("Tenant capacity commitment did not complete")
                    .addDetails(
                        Any.pack(
                            ErrorDetail.newBuilder()
                                .setCode(failure.name())
                                .setMessage("Tenant capacity commitment did not complete")
                                .build()))
                    .build());
        var verified = TenantCapacityAdmissionGrpcCodec.validateFailure(oldTransport);
        assertThat(verified.getStatus().getCode()).isEqualTo(status);
        assertThat(StatusProto.fromThrowable(verified).getDetailsList()).isEmpty();
      } else {
        var canonical = failure.toStatusException();
        assertThat(TenantCapacityAdmissionGrpcCodec.validateFailure(canonical)).isSameAs(canonical);
      }
    }
    var deadline = Status.DEADLINE_EXCEEDED.asRuntimeException();
    assertThat(TenantCapacityAdmissionGrpcCodec.validateFailure(deadline)).isSameAs(deadline);
    var claimedFence =
        StatusProto.toStatusRuntimeException(
            com.google.rpc.Status.newBuilder()
                .setCode(Status.Code.UNAVAILABLE.value())
                .addDetails(Any.pack(ErrorDetail.newBuilder().setCode("FENCE_REJECTED").build()))
                .build());
    var verified = TenantCapacityAdmissionGrpcCodec.validateFailure(claimedFence);
    assertThat(verified.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(StatusProto.fromThrowable(verified).getDetailsList()).isEmpty();
  }

  @Test
  void domainRefusalsRequireTheExactOriginalAndExclusiveResponseAlternative() {
    Request creatingRequest = CapacityAdmissionTestFixture.playerRequest();
    var commitment =
        TenantCapacityAdmissionGrpcCodec.toResponse(creatingRequest, result(creatingRequest));
    assertThat(TenantCapacityAdmissionGrpcCodec.readRefusal(creatingRequest, commitment)).isEmpty();
    assertThat(TenantCapacityAdmissionGrpcCodec.requireResponse(creatingRequest, commitment))
        .isEqualTo(result(creatingRequest));
    var exactRefusal =
        TenantCapacityAdmissionGrpcCodec.toRefusal(
            creatingRequest, Failure.CAPACITY_QUOTA_EXCEEDED, UUID.randomUUID());
    var mixed = commitment.toBuilder().addRefusal(exactRefusal.getRefusal(0)).build();
    assertThatThrownBy(
            () -> TenantCapacityAdmissionGrpcCodec.requireResponse(creatingRequest, mixed))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.readRefusal(creatingRequest, mixed))
        .isInstanceOf(IllegalArgumentException.class);
    for (var code : List.of(Failure.TENANT_BILLING_BLOCKED, Failure.CAPACITY_QUOTA_EXCEEDED)) {
      Request request =
          CapacityAdmissionTestFixture.playerRequest(code == Failure.CAPACITY_QUOTA_EXCEEDED);
      UUID decisionId = code.supportsDurableDenial() ? UUID.randomUUID() : null;
      var response = TenantCapacityAdmissionGrpcCodec.toRefusal(request, code, decisionId);
      assertThat(TenantCapacityAdmissionGrpcCodec.readRefusal(request, response)).contains(code);
      assertThat(TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response))
          .contains(new Refusal(code, decisionId));
      if (decisionId != null) {
        assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.toRefusal(request, code))
            .isInstanceOf(IllegalArgumentException.class);
        var withoutReceipt =
            response.toBuilder()
                .setRefusal(0, response.getRefusal(0).toBuilder().clearDurableDenialId())
                .build();
        assertThatThrownBy(
                () -> TenantCapacityAdmissionGrpcCodec.readRefusal(request, withoutReceipt))
            .isInstanceOf(IllegalArgumentException.class);
      }
      assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.requireResponse(request, response))
          .isInstanceOf(IllegalArgumentException.class);
      for (var malformed :
          List.of(
              response.toBuilder().clearRefusal().build(),
              response.toBuilder().addRefusal(response.getRefusal(0)).build(),
              response.toBuilder().addCommitment(commitment.getCommitment(0)).build(),
              response.toBuilder()
                  .setRefusal(0, response.getRefusal(0).toBuilder().setCapacityRearmFence(0, 2))
                  .build(),
              response.toBuilder()
                  .setRefusal(
                      0,
                      response.getRefusal(0).toBuilder()
                          .setTenantId(0, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"))
                  .build(),
              response.toBuilder()
                  .setRefusal(
                      0,
                      response.getRefusal(0).toBuilder()
                          .setAdmissionAttemptId(0, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"))
                  .build(),
              response.toBuilder()
                  .setRefusal(
                      0, response.getRefusal(0).toBuilder().setMutationDigest(0, "b".repeat(64)))
                  .build(),
              response.toBuilder()
                  .setRefusal(0, response.getRefusal(0).toBuilder().setCodeValue(0, 999))
                  .build())) {
        assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.readRefusal(request, malformed))
            .isInstanceOf(IllegalArgumentException.class);
      }
    }
  }

  @Test
  void creatingEvidenceCannotCarryBillingRefusalOnEncodeOrDecode() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    assertThat(request.evidence().permitsCreation()).isTrue();
    assertThatThrownBy(() ->
            TenantCapacityAdmissionGrpcCodec.toRefusal(request, Failure.TENANT_BILLING_BLOCKED))
        .isInstanceOf(IllegalArgumentException.class);
    var quota =
        TenantCapacityAdmissionGrpcCodec.toRefusal(
            request, Failure.CAPACITY_QUOTA_EXCEEDED, UUID.randomUUID());
    var billing =
        quota.toBuilder()
            .setRefusal(
                0,
                quota.getRefusal(0).toBuilder()
                    .clearDurableDenialId()
                    .setCode(
                        0,
                        net.firedevops.firemud.account.v1.TenantCapacityAdmissionRefusal.Code
                            .TENANT_BILLING_BLOCKED))
            .build();
    assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, billing))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void nonCreatingEvidenceCannotCarryQuotaRefusal() {
    var request = CapacityAdmissionTestFixture.playerRequest(false);
    var billing =
        TenantCapacityAdmissionGrpcCodec.toRefusal(request, Failure.TENANT_BILLING_BLOCKED);
    assertThat(TenantCapacityAdmissionGrpcCodec.readRefusal(request, billing))
        .contains(Failure.TENANT_BILLING_BLOCKED);
    var denialId = UUID.randomUUID();
    assertThatThrownBy(() ->
            TenantCapacityAdmissionGrpcCodec.toRefusal(
                request, Failure.CAPACITY_QUOTA_EXCEEDED, denialId))
        .isInstanceOf(IllegalArgumentException.class);
    var quota =
        billing.toBuilder()
            .setRefusal(
                0,
                billing.getRefusal(0).toBuilder()
                    .addDurableDenialId(denialId.toString())
                    .setCode(
                        0,
                        net.firedevops.firemud.account.v1.TenantCapacityAdmissionRefusal.Code
                            .CAPACITY_QUOTA_EXCEEDED))
            .build();
    assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.readRefusal(request, quota))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void nonExpandingRequestCannotCarryQuotaRefusal() {
    var original = CapacityAdmissionTestFixture.playerRequest();
    var request =
        new Request(
                original.identity(),
                original.admissionAttemptId(),
                1,
                original.targetNamespace(),
                original.context(),
                TenantCapacityAdmission.Operation.NON_EXPANDING_RECOVERY,
                original.requestedShape(),
                original.requestedShape(),
                original.evidence(),
                0L,
                null)
            .withDigest();
    request.requireStructurallyValid();
    var id = UUID.randomUUID();
    assertThatThrownBy(() ->
            TenantCapacityAdmissionGrpcCodec.toRefusal(
                request, Failure.CAPACITY_QUOTA_EXCEEDED, id))
        .isInstanceOf(IllegalArgumentException.class);
    var quota =
        TenantCapacityAdmissionGrpcCodec.toRefusal(original, Failure.CAPACITY_QUOTA_EXCEEDED, id);
    var forged =
        quota.toBuilder()
            .setRefusal(
                0, quota.getRefusal(0).toBuilder().setMutationDigest(0, request.mutationDigest()))
            .build();
    assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, forged))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void nonExpandingRequestCannotCarryBillingRefusal() {
    var original = CapacityAdmissionTestFixture.playerRequest(false);
    var request =
        new Request(
                original.identity(),
                original.admissionAttemptId(),
                1,
                original.targetNamespace(),
                original.context(),
                TenantCapacityAdmission.Operation.NON_EXPANDING_RECOVERY,
                original.requestedShape(),
                original.requestedShape(),
                original.evidence(),
                0L,
                null)
            .withDigest();
    request.requireStructurallyValid();
    assertThatThrownBy(() ->
            TenantCapacityAdmissionGrpcCodec.toRefusal(request, Failure.TENANT_BILLING_BLOCKED))
        .isInstanceOf(IllegalArgumentException.class);
    var billing =
        TenantCapacityAdmissionGrpcCodec.toRefusal(original, Failure.TENANT_BILLING_BLOCKED);
    var mismatchedOperation =
        billing.toBuilder()
            .setRefusal(
                0, billing.getRefusal(0).toBuilder().setMutationDigest(0, request.mutationDigest()))
            .build();
    assertThatThrownBy(
            () -> TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, mismatchedOperation))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void matchedRearmCannotCarryEitherOriginalRefusal() {
    for (var code : List.of(Failure.TENANT_BILLING_BLOCKED, Failure.CAPACITY_QUOTA_EXCEEDED)) {
      var original =
          CapacityAdmissionTestFixture.playerRequest(code == Failure.CAPACITY_QUOTA_EXCEEDED);
      var request =
          new Request(
                  original.identity(),
                  UUID.randomUUID(),
                  2,
                  original.targetNamespace(),
                  original.context(),
                  original.operation(),
                  original.priorShape(),
                  original.requestedShape(),
                  original.evidence(),
                  original.capacityDelta(),
                  null)
              .withDigest();
      assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.toRefusal(request, code))
          .isInstanceOf(IllegalArgumentException.class);
      var originalRefusal =
          TenantCapacityAdmissionGrpcCodec.toRefusal(
              original, code, code.supportsDurableDenial() ? UUID.randomUUID() : null);
      var wire =
          originalRefusal.toBuilder()
              .setRefusal(
                  0,
                  originalRefusal.getRefusal(0).toBuilder()
                      .setAdmissionAttemptId(0, request.admissionAttemptId().toString())
                      .setCapacityRearmFence(0, request.capacityRearmFence())
                      .setMutationDigest(0, request.mutationDigest()))
              .build();
      assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, wire))
          .isInstanceOf(IllegalArgumentException.class);
      if (code == Failure.CAPACITY_QUOTA_EXCEEDED) {
        var id = UUID.randomUUID();
        assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.toRefusal(request, code, id))
            .isInstanceOf(IllegalArgumentException.class);
        var forged =
            wire.toBuilder()
                .setRefusal(0, wire.getRefusal(0).toBuilder().addDurableDenialId(id.toString()))
                .build();
        assertThatThrownBy(
                () -> TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, forged))
            .isInstanceOf(IllegalArgumentException.class);
      }
    }
  }

  @Test
  void onlyExactQuotaRefusalMayCarryOneCanonicalNonnilAccountDecisionId() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var decisionId = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
    var response =
        TenantCapacityAdmissionGrpcCodec.toRefusal(
            request, Failure.CAPACITY_QUOTA_EXCEEDED, decisionId);
    assertThat(TenantCapacityAdmissionGrpcCodec.readRefusalDetails(request, response))
        .contains(new Refusal(Failure.CAPACITY_QUOTA_EXCEEDED, decisionId));
    assertThat(TenantCapacityAdmissionGrpcCodec.readRefusal(request, response))
        .contains(Failure.CAPACITY_QUOTA_EXCEEDED);

    var receipt = response.getRefusal(0);
    for (var malformed :
        List.of(
            receipt.toBuilder().addDurableDenialId(decisionId.toString()).build(),
            receipt.toBuilder().setDurableDenialId(0, "").build(),
            receipt.toBuilder().setDurableDenialId(0, new UUID(0, 0).toString()).build(),
            receipt.toBuilder()
                .setDurableDenialId(0, decisionId.toString().toUpperCase(Locale.ROOT))
                .build(),
            receipt.toBuilder().setCapacityRearmFence(0, 2).build())) {
      assertThatThrownBy(() ->
              TenantCapacityAdmissionGrpcCodec.readRefusalDetails(
                  request, response.toBuilder().setRefusal(0, malformed).build()))
          .isInstanceOf(IllegalArgumentException.class);
    }
    var billingRequest = CapacityAdmissionTestFixture.playerRequest(false);
    var billing =
        TenantCapacityAdmissionGrpcCodec.toRefusal(billingRequest, Failure.TENANT_BILLING_BLOCKED);
    var forgedBilling =
        billing.toBuilder()
            .setRefusal(
                0, billing.getRefusal(0).toBuilder().addDurableDenialId(decisionId.toString()))
            .build();
    assertThatThrownBy(() ->
            TenantCapacityAdmissionGrpcCodec.readRefusalDetails(billingRequest, forgedBilling))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            TenantCapacityAdmissionGrpcCodec.toRefusal(
                billingRequest, Failure.TENANT_BILLING_BLOCKED, decisionId))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            TenantCapacityAdmissionGrpcCodec.toRefusal(
                request, Failure.CAPACITY_QUOTA_EXCEEDED, new UUID(0, 0)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void exactBothAlternativesRoundTripWithCompleteBundleAndReservationBinding() {
    for (Request request :
        List.of(
            CapacityAdmissionTestFixture.playerRequest(),
            CapacityAdmissionTestFixture.worldRequest(17L))) {
      var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
      assertThat(wire.hasCapacityDelta()).isTrue();
      assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire)).isEqualTo(request);
      Result result = result(request);
      assertThat(
              TenantCapacityAdmissionGrpcCodec.requireResponse(
                  request, TenantCapacityAdmissionGrpcCodec.toResponse(request, result)))
          .isEqualTo(result);
    }
  }

  @Test
  void nonCreatingEvidenceRoundTripsWithoutChangingAnyCanonicalBytes() {
    Request request = CapacityAdmissionTestFixture.playerRequest(false);
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
    var parsed = TenantCapacityAdmissionGrpcCodec.parseRequest(wire);
    assertThat(wire.getAttempt(0).getCanonicalAccountEvidence(0).toByteArray())
        .containsExactly(request.evidence().canonicalBytes());
    assertThat(parsed).isEqualTo(request);
    assertThat(parsed.evidence().canonicalBytes())
        .containsExactly(request.evidence().canonicalBytes());
    assertThat(parsed.evidence().permitsCreation()).isFalse();
    assertThat(TenantCapacityAdmissionGrpcCodec.toRequest(parsed).toByteArray())
        .containsExactly(wire.toByteArray());
    parsed.requireStructurallyValid();
    assertThatThrownBy(parsed::requireCommittable).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void absentNegativeDuplicateUnknownAndMixedCallerContextFailBeforeCommit() {
    Request request = CapacityAdmissionTestFixture.playerRequest();
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(request);
    var unknown =
        UnknownFieldSet.newBuilder()
            .addField(999, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
            .build();
    var world =
        TenantCapacityAdmissionGrpcCodec.toRequest(CapacityAdmissionTestFixture.worldRequest(17L));
    for (var bad :
        List.of(
            wire.toBuilder().clearCapacityDelta().build(),
            wire.toBuilder().setCapacityDelta(-1).build(),
            wire.toBuilder().addAttempt(wire.getAttempt(0)).build(),
            wire.toBuilder().setUnknownFields(unknown).build(),
            wire.toBuilder()
                .setAttempt(
                    0,
                    wire.getAttempt(0).toBuilder()
                        .addWorldContext(world.getAttempt(0).getWorldContext(0)))
                .build(),
            wire.toBuilder()
                .setAttempt(0, wire.getAttempt(0).toBuilder().addCapacityRearmFence(1))
                .build(),
            wire.toBuilder()
                .setAttempt(
                    0,
                    wire.getAttempt(0).toBuilder()
                        .setPlayerContext(
                            0,
                            wire.getAttempt(0).getPlayerContext(0).toBuilder()
                                .addSessionId(
                                    wire.getAttempt(0).getPlayerContext(0).getSessionId(0))))
                .build(),
            wire.toBuilder()
                .setAttempt(
                    0,
                    wire.getAttempt(0).toBuilder()
                        .setPlayerContext(
                            0,
                            wire.getAttempt(0).getPlayerContext(0).toBuilder()
                                .setUnknownFields(unknown)))
                .build())) {
      assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.parseRequest(bad))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void presentZeroSurvivesOnlyExplicitNonExpandingClassification() {
    Request base = CapacityAdmissionTestFixture.worldRequest(0L);
    Request zero =
        new Request(
                base.identity(),
                base.admissionAttemptId(),
                base.capacityRearmFence(),
                base.targetNamespace(),
                base.context(),
                TenantCapacityAdmission.Operation.NON_EXPANDING_RECOVERY,
                new TenantCapacityAdmission.Shape(0, 1, 0),
                new TenantCapacityAdmission.Shape(0, 1, 0),
                base.evidence(),
                0L,
                null)
            .withDigest();
    var wire = TenantCapacityAdmissionGrpcCodec.toRequest(zero);
    assertThat(wire.hasCapacityDelta()).isTrue();
    assertThat(TenantCapacityAdmissionGrpcCodec.parseRequest(wire).capacityDelta()).isZero();
    assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.toRequest(base))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void responseCannotSubstituteAttemptDigestFenceOrEvidenceIdentity() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var wire = TenantCapacityAdmissionGrpcCodec.toResponse(request, result(request));
    for (var bad :
        List.of(
            wire.toBuilder().addCommitment(wire.getCommitment(0)).build(),
            wire.toBuilder()
                .setCommitment(0, wire.getCommitment(0).toBuilder().setCapacityRearmFence(0, 2))
                .build(),
            wire.toBuilder()
                .setCommitment(
                    0, wire.getCommitment(0).toBuilder().setMutationDigest(0, "b".repeat(64)))
                .build(),
            wire.toBuilder()
                .setCommitment(
                    0,
                    wire.getCommitment(0).toBuilder()
                        .setEvaluationIdentity(0, "sha256:" + "b".repeat(64)))
                .build(),
            wire.toBuilder()
                .setCommitment(
                    0,
                    wire.getCommitment(0).toBuilder()
                        .setExpiresAt(0, request.evidence().expiresAt().plusSeconds(1).toString()))
                .build())) {
      assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.requireResponse(request, bad))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void malformedAndOutOfRangeResponseExpiryUseTheInvalidResponseException() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var wire = TenantCapacityAdmissionGrpcCodec.toResponse(request, result(request));
    for (String expires :
        List.of("not-an-instant", "2026-99-02T00:00:00Z", "+1000000001-01-01T00:00:00Z")) {
      var malformed =
          wire.toBuilder()
              .setCommitment(0, wire.getCommitment(0).toBuilder().setExpiresAt(0, expires))
              .build();
      assertThatThrownBy(() -> TenantCapacityAdmissionGrpcCodec.requireResponse(request, malformed))
          .isExactlyInstanceOf(IllegalArgumentException.class);
    }
  }

  private static Result result(Request request) {
    return new Result(
        request.identity(),
        request.admissionAttemptId(),
        request.capacityRearmFence(),
        request.mutationDigest(),
        UUID.fromString("b2222222-2222-4222-8222-222222222222"),
        1,
        CapacityAdmissionTestFixture.NOW.plusSeconds(15),
        State.RESERVED,
        request.evidence().snapshotIdentity(),
        request.evidence().evaluationIdentity());
  }
}
