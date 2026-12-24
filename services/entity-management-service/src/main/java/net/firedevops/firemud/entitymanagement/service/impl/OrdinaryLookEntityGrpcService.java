package net.firedevops.firemud.entitymanagement.service.impl;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryLookEntityServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundResponse;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Entity's part of an ordinary first-walk LOOK, answered only to Game Logic: the looking player is
 * still the exact assigned, unquarantined character, and the instance holds no items. A populated
 * instance is refused until canonical ground ownership exists.
 */
public final class OrdinaryLookEntityGrpcService
    extends OrdinaryLookEntityServiceGrpc.OrdinaryLookEntityServiceImplBase {
  private final String namespace;
  private final PreseededActorAssignmentReceiptService receipts;
  private final DSLContext dsl;
  private final TransactionTemplate transaction;

  public OrdinaryLookEntityGrpcService(
      String namespace,
      PreseededActorAssignmentReceiptService receipts,
      DSLContext dsl,
      PlatformTransactionManager transactions) {
    if (!FirstWalkWorkload.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Ordinary LOOK exists only in playable-dev");
    }
    this.namespace = namespace;
    this.receipts = Objects.requireNonNull(receipts, "receipts");
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    transaction = new TransactionTemplate(transactions);
    transaction.setReadOnly(true);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    transaction.setTimeout(2);
  }

  @Override
  public void readOrdinaryLookGround(
      ReadOrdinaryLookGroundRequest request,
      StreamObserver<ReadOrdinaryLookGroundResponse> observer) {
    var refusal =
        GrpcWorkloadOnlyGuard.refusal(GrpcPeerIdentity.current(), "game-logic-service", namespace);
    if (refusal.isPresent()) {
      observer.onError(refusal.get().asRuntimeException());
      return;
    }
    var room = request.getRoom();
    final PreseededActorAssignmentGrpcCodec.ReceiptReadRequest selector;
    try {
      var target = request.getActor().getExpectedTarget();
      if (!request.hasActor()
          || !request.hasRoom()
          || !request.getUnknownFields().asMap().isEmpty()
          || !room.getUnknownFields().asMap().isEmpty()
          || request.getActor().getSchemaVersion() != 1
          || target.hasFixturePolicySeal()
          || !room.getRoomInstanceId().matches("R-[1-9][0-9]{0,18}")
          || !room.getTenantId().equals(target.getCanonicalTenantUuid())
          || !room.getGameInstanceId().equals(target.getGameInstanceId())) {
        throw new IllegalArgumentException("An exact ordinary LOOK actor and room are required");
      }
      selector = PreseededActorAssignmentGrpcCodec.fromReceiptReadRequest(request.getActor());
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    ReadOrdinaryLookGroundResponse response;
    try {
      var actor = receipts.read(selector.receiptRequest());
      if (actor.isEmpty()
          || !Boolean.FALSE.equals(
              transaction.execute(status -> {
                dsl.execute("SET LOCAL statement_timeout = '1000ms'");
                return RunOwnedFixtureLookEntityGrpcService.groundSourceExists(
                    dsl, room.getGameInstanceId());
              }))) {
        observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
        return;
      }
      response =
          ReadOrdinaryLookGroundResponse.newBuilder()
              .setActor(
                  PreseededActorAssignmentGrpcCodec.toReceiptReadResponse(
                      selector, actor.orElseThrow()))
              .setRoom(room)
              .setEntitySnapshotId(
                  room.getTenantId()
                      + ":"
                      + room.getGameInstanceId()
                      + ":"
                      + room.getRoomInstanceId())
              .setEmptyGroundVerified(true)
              .build();
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }
}
