package net.firedevops.firemud.accountservice.service.session;

import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevOperatorTerminal;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc;

/** Only real authenticated target-owner readback can produce a terminal for settlement. */
final class AccountDevOperatorTargetReadback implements AccountDevOperatorAuthority.TargetReadback {
  private static final String GDS = "spiffe://firemud/ns/playable-dev/sa/game-design-service";
  private static final String ENTITY =
      "spiffe://firemud/ns/playable-dev/sa/entity-management-service";
  private static final int ENTITY_WIRE_BYTES = 16 * 1024;
  private final DevInitialDraftCreationServiceGrpc.DevInitialDraftCreationServiceBlockingStub gds;
  private final OrdinaryDevPreseededActorAssignmentServiceGrpc
          .OrdinaryDevPreseededActorAssignmentServiceBlockingStub
      entity;

  AccountDevOperatorTargetReadback(ManagedChannel gdsChannel, ManagedChannel entityChannel) {
    gds =
        DevInitialDraftCreationServiceGrpc.newBlockingStub(Objects.requireNonNull(gdsChannel))
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(GDS))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(GDS))
            .withMaxInboundMessageSize(DevInitialDraftCreationGrpcCodec.MAX_RESPONSE_WIRE_BYTES)
            .withMaxOutboundMessageSize(DevInitialDraftCreationGrpcCodec.MAX_REQUEST_WIRE_BYTES);
    entity =
        OrdinaryDevPreseededActorAssignmentServiceGrpc.newBlockingStub(
                Objects.requireNonNull(entityChannel))
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(ENTITY))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(ENTITY))
            .withMaxInboundMessageSize(ENTITY_WIRE_BYTES)
            .withMaxOutboundMessageSize(ENTITY_WIRE_BYTES);
  }

  @Override
  public void requireExactRequest(
      DevOperatorAction action, byte[] canonicalRequest, byte[] ownerRequest) {
    switch (action.kind()) {
      case CREATE_DRAFT -> draft(action, canonicalRequest, ownerRequest);
      case ASSIGN_PRESEEDED -> assignment(action, canonicalRequest, ownerRequest);
    }
  }

  /** Entity records the decision in its own transaction; the caller still reads it back. */
  @Override
  public void resolveExpiredAssignment(
      DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
    var original = assignment(grant.action(), canonicalRequest, ownerRequest);
    OrdinaryDevPreseededAssignmentWire.terminal(
        grant,
        canonicalRequest,
        original,
        entity.withDeadlineAfter(10, TimeUnit.SECONDS).resolveExpiredAssignment(original));
  }

  /**
   * A missing, malformed or ambiguous response propagates as unavailable. Only the target owner's
   * retained refusal means that a request was not applied; expiry or absence never does.
   */
  @Override
  public DevOperatorTerminal readOriginal(
      DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
    var action = grant.action();
    return switch (action.kind()) {
      case CREATE_DRAFT -> {
        var original = draft(action, canonicalRequest, ownerRequest);
        UUID id = UUID.randomUUID();
        var response =
            gds.withDeadlineAfter(4, TimeUnit.SECONDS)
                .readInitialDraftReceipt(DevInitialDraftCreationGrpcCodec.request(id, original));
        var receipt = DevInitialDraftCreationGrpcCodec.verifyResponse(id, original, response);
        if (!grant.digest().equals(receipt.originalGrantDigest())) throw invalid();
        yield new DevOperatorTerminal(
            action, DevOperatorCustody.Outcome.COMMITTED, receipt.canonicalBytes());
      }
      case ASSIGN_PRESEEDED -> {
        var original = assignment(action, canonicalRequest, ownerRequest);
        yield OrdinaryDevPreseededAssignmentWire.terminal(
            grant,
            canonicalRequest,
            original,
            entity.withDeadlineAfter(4, TimeUnit.SECONDS).readAssignmentOutcome(original));
      }
    };
  }

  private static DevInitialDraftCreationRequest draft(
      DevOperatorAction action, byte[] canonical, byte[] wire) {
    var request = DevInitialDraftCreationGrpcCodec.decodeRequest(wire);
    if (!action.equals(request.action())
        || !Arrays.equals(canonical, request.canonicalBytes())
        || !Arrays.equals(wire, canonical)) throw invalid();
    return request;
  }

  private static AssignPreseededActorRequest assignment(
      DevOperatorAction action, byte[] canonical, byte[] wire) {
    if (wire.length > ENTITY_WIRE_BYTES) throw invalid();
    try {
      var request = AssignPreseededActorRequest.parseFrom(wire);
      if (!Arrays.equals(wire, request.toByteArray())) throw invalid();
      OrdinaryDevPreseededAssignmentWire.requireAction(action, canonical, request);
      return request;
    } catch (InvalidProtocolBufferException malformed) {
      throw invalid();
    }
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException(
        "Exact original developer operator owner receipt unavailable");
  }
}
