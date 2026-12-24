package net.firedevops.firemud.entitymanagement.service.impl;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository.OrdinaryDevAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.service.OrdinaryDevPreseededActorAssignmentOwner;
import net.firedevops.firemud.entitymanagement.service.OrdinaryDevPreseededActorAssignmentOwner.Outcome;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentRequest;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorResponse;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentOutcome;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentRefusal;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentServiceGrpc;

/** Game Session alone assigns; Account alone reads or settles what Entity recorded. */
public final class OrdinaryDevPreseededActorAssignmentIngress
    extends OrdinaryDevPreseededActorAssignmentServiceGrpc
        .OrdinaryDevPreseededActorAssignmentServiceImplBase {
  private static final String PEER_PREFIX =
      "spiffe://firemud/ns/" + DevOperatorAction.NAMESPACE + "/sa/";
  private final OrdinaryDevPreseededActorAssignmentOwner owner;

  public OrdinaryDevPreseededActorAssignmentIngress(
      OrdinaryDevPreseededActorAssignmentOwner owner) {
    this.owner = Objects.requireNonNull(owner, "owner");
  }

  @Override
  public void assignPreseededActor(
      AssignPreseededActorRequest wire, StreamObserver<AssignPreseededActorResponse> out) {
    var request = accept("game-session-service", wire, out);
    if (request == null) return;
    final AssignPreseededActorResponse response;
    try {
      response = PreseededActorAssignmentGrpcCodec.toResponse(request, owner.assign(request));
    } catch (OrdinaryDevPreseededActorAssignmentOwner.Unsettled unsettled) {
      out.onError(
          Status.UNAVAILABLE
              .withDescription("Assignment settlement is unavailable; retry the same request")
              .asRuntimeException());
      return;
    } catch (RuntimeException failure) {
      out.onError(CanonicalPreseededActorAssignmentGrpcService.toAssignmentFailureStatus(failure));
      return;
    }
    out.onNext(response);
    out.onCompleted();
  }

  @Override
  public void readAssignmentReceipt(
      AssignPreseededActorRequest wire,
      StreamObserver<OrdinaryDevPreseededActorAssignmentReceipt> out) {
    var request = accept("account-service", wire, out);
    if (request == null) return;
    final OrdinaryDevPreseededActorAssignmentReceipt response;
    try {
      var stored = owner.readReceipt(request);
      if (stored.isEmpty()) {
        out.onError(
            Status.NOT_FOUND
                .withDescription("Exact committed ordinary assignment not found")
                .asRuntimeException());
        return;
      }
      response = receipt(wire, stored.get());
    } catch (RuntimeException failure) {
      out.onError(
          Status.UNAVAILABLE
              .withDescription("Ordinary assignment receipt is unavailable")
              .asRuntimeException());
      return;
    }
    out.onNext(response);
    out.onCompleted();
  }

  @Override
  public void resolveExpiredAssignment(
      AssignPreseededActorRequest wire,
      StreamObserver<OrdinaryDevPreseededActorAssignmentOutcome> out) {
    outcome(wire, out, request -> Optional.of(owner.resolveExpired(request)));
  }

  @Override
  public void readAssignmentOutcome(
      AssignPreseededActorRequest wire,
      StreamObserver<OrdinaryDevPreseededActorAssignmentOutcome> out) {
    outcome(wire, out, owner::readOutcome);
  }

  private static void outcome(
      AssignPreseededActorRequest wire,
      StreamObserver<OrdinaryDevPreseededActorAssignmentOutcome> out,
      Function<PreseededActorAssignmentRequest, Optional<Outcome>> read) {
    var request = accept("account-service", wire, out);
    if (request == null) return;
    final OrdinaryDevPreseededActorAssignmentOutcome response;
    try {
      var stored = read.apply(request);
      if (stored.isEmpty()) {
        out.onError(
            Status.NOT_FOUND
                .withDescription("Ordinary assignment outcome is not decided")
                .asRuntimeException());
        return;
      }
      var result = OrdinaryDevPreseededActorAssignmentOutcome.newBuilder().setSchemaVersion(1);
      switch (stored.get()) {
        case Outcome.Committed committed ->
            result.setCommitted(receipt(wire, committed.receipt()));
        case Outcome.Refused refused ->
            result.setRefused(
                OrdinaryDevPreseededActorAssignmentRefusal.newBuilder()
                    .setSchemaVersion(1)
                    .setIntent(wire)
                    .setOriginalGrantDigest(refused.refusal().originalGrantDigest())
                    .setExpiredGrantEpochMillis(
                        refused.refusal().originalGrantValidBeforeEpochMillis()));
      }
      response = result.build();
    } catch (RuntimeException failure) {
      out.onError(
          Status.UNAVAILABLE
              .withDescription("Ordinary assignment outcome is unavailable")
              .asRuntimeException());
      return;
    }
    out.onNext(response);
    out.onCompleted();
  }

  private static OrdinaryDevPreseededActorAssignmentReceipt receipt(
      AssignPreseededActorRequest wire, OrdinaryDevAssignmentReceipt retained) {
    var receipt = retained.receipt();
    return OrdinaryDevPreseededActorAssignmentReceipt.newBuilder()
        .setSchemaVersion(1)
        .setIntent(wire)
        .setCharacterUuid(receipt.characterUuid().toString())
        .setPublishedOwnerProofDigest(receipt.publishedOwnerProofDigest())
        .setAccountStagingEvidenceDigest(receipt.eligibilityEvidenceDigest())
        .setAccountAuthoritySnapshotDigest(receipt.accountAuthoritySnapshotDigest())
        .setMembershipAuthorityGeneration(receipt.membershipAuthorityGeneration())
        .setOriginalGrantDigest(retained.originalGrantDigest())
        .build();
  }

  private static PreseededActorAssignmentRequest accept(
      String service, AssignPreseededActorRequest wire, StreamObserver<?> out) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !(PEER_PREFIX + service).equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()) {
      out.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return null;
    }
    try {
      OrdinaryDevPreseededAssignmentWire.canonicalIntent(wire);
      return PreseededActorAssignmentGrpcCodec.fromRequest(wire);
    } catch (RuntimeException malformed) {
      out.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Exact ordinary assignment request required")
              .asRuntimeException());
      return null;
    }
  }
}
