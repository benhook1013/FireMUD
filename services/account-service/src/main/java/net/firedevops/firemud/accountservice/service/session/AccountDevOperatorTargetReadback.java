package net.firedevops.firemud.accountservice.service.session;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevOperatorTerminal;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRefusal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc;
import net.firedevops.firemud.gamesession.v1.FirstWalkLaunchReceiptReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptRequest;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptResponse;
import net.firedevops.firemud.gamesession.v1.ResolveExpiredFirstWalkLaunchRequest;

/** Only real authenticated target-owner readback can produce a terminal for settlement. */
final class AccountDevOperatorTargetReadback implements AccountDevOperatorAuthority.TargetReadback {
  private static final String GDS = "spiffe://firemud/ns/playable-dev/sa/game-design-service";
  private static final String ENTITY =
      "spiffe://firemud/ns/playable-dev/sa/entity-management-service";
  private static final String GAME_SESSION =
      "spiffe://firemud/ns/playable-dev/sa/game-session-service";
  private static final int LAUNCH_WIRE_BYTES =
      OrdinaryFirstWalkLaunchResult.MAX_CANONICAL_BYTES + 128;
  private static final int ENTITY_WIRE_BYTES = 16 * 1024;
  private final DevInitialDraftCreationServiceGrpc.DevInitialDraftCreationServiceBlockingStub gds;
  private final OrdinaryDevPreseededActorAssignmentServiceGrpc
          .OrdinaryDevPreseededActorAssignmentServiceBlockingStub
      entity;
  private final FirstWalkLaunchReceiptReadServiceGrpc.FirstWalkLaunchReceiptReadServiceBlockingStub
      launches;
  private final Predicate<String> expiredLaunches;

  /**
   * {@code expiredLaunches} closes a launch's World steps and answers whether none can activate.
   */
  AccountDevOperatorTargetReadback(
      ManagedChannel gdsChannel,
      ManagedChannel entityChannel,
      ManagedChannel gameSessionChannel,
      Predicate<String> expiredLaunches) {
    this.expiredLaunches = Objects.requireNonNull(expiredLaunches);
    launches =
        FirstWalkLaunchReceiptReadServiceGrpc.newBlockingStub(
                Objects.requireNonNull(gameSessionChannel))
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(GAME_SESSION))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(GAME_SESSION))
            .withMaxInboundMessageSize(LAUNCH_WIRE_BYTES)
            .withMaxOutboundMessageSize(LAUNCH_WIRE_BYTES);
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
      case LAUNCH_FIRST_WALK -> launch(action, canonicalRequest, ownerRequest);
    }
  }

  /** The target records the decision in its own transaction; the caller still reads it back. */
  @Override
  public void resolveExpired(DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
    var action = grant.action();
    switch (action.kind()) {
      case CREATE_DRAFT -> {
        var original = draft(action, canonicalRequest, ownerRequest);
        UUID id = UUID.randomUUID();
        draftOutcome(
            grant,
            DevInitialDraftCreationGrpcCodec.verifyOutcome(
                id,
                original,
                gds.withDeadlineAfter(10, TimeUnit.SECONDS)
                    .resolveExpiredInitialDraft(
                        DevInitialDraftCreationGrpcCodec.request(id, original))));
      }
      case ASSIGN_PRESEEDED -> {
        var original = assignment(action, canonicalRequest, ownerRequest);
        OrdinaryDevPreseededAssignmentWire.terminal(
            grant,
            canonicalRequest,
            original,
            entity.withDeadlineAfter(10, TimeUnit.SECONDS).resolveExpiredAssignment(original));
      }
      case LAUNCH_FIRST_WALK -> {
        var original = launch(action, canonicalRequest, ownerRequest);
        if (finished(original)) return;
        // World answers first, so Game Session never refuses a launch World could still activate.
        boolean activationExcluded = expiredLaunches.test(original.controlPlaneRequestId());
        launchTerminal(
            grant,
            original,
            launches
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .resolveExpiredFirstWalkLaunch(
                    ResolveExpiredFirstWalkLaunchRequest.newBuilder()
                        .setSchemaVersion(1)
                        .setActivationExcluded(activationExcluded)
                        .setCanonicalRefusal(
                            ByteString.copyFrom(launchRefusal(grant, original).canonicalBytes()))
                        .build()));
      }
    }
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
                .readInitialDraftOutcome(DevInitialDraftCreationGrpcCodec.request(id, original));
        yield draftOutcome(
            grant, DevInitialDraftCreationGrpcCodec.verifyOutcome(id, original, response));
      }
      case ASSIGN_PRESEEDED -> {
        var original = assignment(action, canonicalRequest, ownerRequest);
        var response =
            entity.withDeadlineAfter(4, TimeUnit.SECONDS).readAssignmentOutcome(original);
        yield OrdinaryDevPreseededAssignmentWire.terminal(
            grant, canonicalRequest, original, response);
      }
      case LAUNCH_FIRST_WALK -> {
        var original = launch(action, canonicalRequest, ownerRequest);
        yield launchTerminal(grant, original, readLaunch(original));
      }
    };
  }

  /** Game Session already keeps the answer, so it can settle while the authorization is live. */
  private boolean finished(OrdinaryFirstWalkLaunchRequest original) {
    try {
      readLaunch(original);
      return true;
    } catch (StatusRuntimeException failure) {
      if (failure.getStatus().getCode() == Status.Code.FAILED_PRECONDITION) return false;
      throw failure;
    }
  }

  private ReadFirstWalkLaunchReceiptResponse readLaunch(OrdinaryFirstWalkLaunchRequest original) {
    return launches
        .withDeadlineAfter(4, TimeUnit.SECONDS)
        .readFirstWalkLaunchReceipt(
            ReadFirstWalkLaunchReceiptRequest.newBuilder()
                .setSchemaVersion(1)
                .setOperatorOperationId(original.operatorOperationId().toString())
                .setRequestDigest(original.digest())
                .build());
  }

  private static OrdinaryFirstWalkLaunchRequest launch(
      DevOperatorAction action, byte[] canonical, byte[] wire) {
    var request = OrdinaryFirstWalkLaunchRequest.decode(wire);
    if (!Arrays.equals(wire, canonical)
        || !action.equals(
            request.operatorAction(
                action.tenantCreationOperationId(), action.tenantCreationReceiptDigest()))) {
      throw invalid();
    }
    return request;
  }

  private static DevOperatorTerminal draftOutcome(
      DevOperatorGrant grant, DevInitialDraftOutcome outcome) {
    if (!grant.digest().equals(outcome.originalGrantDigest())
        || (outcome instanceof DevInitialDraftOutcome.Refused refused
            && refused.expiredGrantEpochMillis() != grant.validBeforeEpochMillis())) {
      throw invalid();
    }
    return new DevOperatorTerminal(grant.action(), outcome.outcome(), outcome.canonicalBytes());
  }

  private static OrdinaryFirstWalkLaunchRefusal launchRefusal(
      DevOperatorGrant grant, OrdinaryFirstWalkLaunchRequest original) {
    return new OrdinaryFirstWalkLaunchRefusal(
        original.operatorOperationId(),
        original.digest(),
        grant.digest(),
        grant.validBeforeEpochMillis());
  }

  static DevOperatorTerminal launchTerminal(
      DevOperatorGrant grant,
      OrdinaryFirstWalkLaunchRequest original,
      ReadFirstWalkLaunchReceiptResponse response) {
    String operation = original.operatorOperationId().toString();
    if (response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || !operation.equals(response.getOperatorOperationId())
        || response.getCanonicalLaunchReceipt().isEmpty()
            == response.getCanonicalRefusal().isEmpty()) throw invalid();
    if (!response.getCanonicalRefusal().isEmpty()) {
      var refusal =
          OrdinaryFirstWalkLaunchRefusal.decode(response.getCanonicalRefusal().toByteArray());
      if (!refusal.equals(launchRefusal(grant, original))) throw invalid();
      return new DevOperatorTerminal(
          grant.action(), DevOperatorCustody.Outcome.NOT_APPLIED, refusal.canonicalBytes());
    }
    var receipt =
        OrdinaryFirstWalkLaunchResult.decode(response.getCanonicalLaunchReceipt().toByteArray());
    if (!original.operatorOperationId().equals(receipt.operatorOperationId())
        || !original.digest().equals(receipt.requestDigest())) throw invalid();
    return new DevOperatorTerminal(
        grant.action(), DevOperatorCustody.Outcome.COMMITTED, receipt.canonicalBytes());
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
