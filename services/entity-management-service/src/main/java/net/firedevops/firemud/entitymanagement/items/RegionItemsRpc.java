package net.firedevops.firemud.entitymanagement.items;

import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.security.PrivateMethodAccess;
import net.firedevops.firemud.entitymanagement.service.impl.RegionLookEntities;
import net.firedevops.firemud.entitymanagement.service.impl.RegionLookRpc;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchRequest;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionHealthServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionLookServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.SetUpWorldItemsRequest;
import net.firedevops.firemud.entitymanagement.v1.SetUpWorldItemsResponse;
import org.jooq.DSLContext;

/** Bound only on the private regional listener. The caller grant covers the exact handler. */
public final class RegionItemsRpc extends RegionItemsServiceGrpc.RegionItemsServiceImplBase {
  private final PrivateMethodAccess access;
  private final RegionItemRepository items;
  private final DSLContext dsl;
  private final WorldItemSetup setup;

  private RegionItemsRpc(
      PrivateMethodAccess access,
      RegionItemRepository items,
      DSLContext dsl,
      WorldItemSetup setup) {
    this.access = access;
    this.items = items;
    this.dsl = ItemReads.timed(dsl);
    this.setup = setup;
  }

  public static List<ServerServiceDefinition> bind(
      DSLContext dsl, RegionItemRepository items, WorldItemSetup setup) {
    var access =
        new PrivateMethodAccess(
            Map.of(
                PrivateMethodAccess.workload(FirstWalkWorkload.NAMESPACE, "game-logic-service"),
                    Set.of(
                        RegionLookServiceGrpc.getReadLookEntitiesMethod().getFullMethodName(),
                        RegionLookServiceGrpc.getReadLookContentsMethod().getFullMethodName(),
                        RegionItemsServiceGrpc.getReadItemFactsMethod().getFullMethodName(),
                        RegionItemsServiceGrpc.getReadCarriedMethod().getFullMethodName()),
                PrivateMethodAccess.workload(FirstWalkWorkload.NAMESPACE, "game-session-service"),
                    Set.of(
                        RegionHealthServiceGrpc.getReadRegionHealthMethod().getFullMethodName(),
                        RegionItemsServiceGrpc.getApplyItemBatchMethod().getFullMethodName(),
                        RegionItemsServiceGrpc.getSetUpWorldItemsMethod().getFullMethodName(),
                        RegionItemsServiceGrpc.getSettleRegionMethod().getFullMethodName())));
    var look = new RegionLookRpc(access::requireCaller, new RegionLookEntities(dsl));
    return access.bind(
        List.of(
            look.bindService(),
            new RegionItemsRpc(access, items, dsl, setup).bindService(),
            new RegionHealthRpc(access, dsl).bindService()));
  }

  @Override
  public void readItemFacts(
      ReadItemFactsRequest request, StreamObserver<ReadItemFactsResponse> reply) {
    handle(
        RegionItemsServiceGrpc.getReadItemFactsMethod(),
        reply,
        () -> items.facts(request),
        snapshot -> {
          for (var facts : snapshot.getFactsList()) {
            if (io.grpc.Context.current().isCancelled()) return;
            var frame =
                ReadItemFactsResponse.newBuilder()
                    .setTurn(snapshot.getTurn())
                    .addFacts(facts)
                    .build();
            // Keep the ordinary 4 MiB transport limit. Never send a partial holder.
            if (frame.getSerializedSize() > 4 * 1024 * 1024) {
              frame =
                  frame.toBuilder()
                      .setFacts(0, facts.toBuilder().clearItems().setUnreadable(true))
                      .build();
            }
            reply.onNext(frame);
          }
        });
  }

  @Override
  public void readCarried(ReadCarriedRequest request, StreamObserver<ReadCarriedResponse> reply) {
    handle(
        RegionItemsServiceGrpc.getReadCarriedMethod(),
        reply,
        () -> ItemReads.carried(dsl, request));
  }

  @Override
  public void applyItemBatch(
      ApplyItemBatchRequest request, StreamObserver<ApplyItemBatchResponse> reply) {
    handle(
        RegionItemsServiceGrpc.getApplyItemBatchMethod(),
        reply,
        () -> {
          if (!request.getUnknownFields().asMap().isEmpty())
            throw Status.INVALID_ARGUMENT.asRuntimeException();
          return items.apply(request.getBatch());
        });
  }

  @Override
  public void setUpWorldItems(
      SetUpWorldItemsRequest request, StreamObserver<SetUpWorldItemsResponse> reply) {
    handle(
        RegionItemsServiceGrpc.getSetUpWorldItemsMethod(),
        reply,
        () -> {
          setup.install(request);
          return SetUpWorldItemsResponse.getDefaultInstance();
        });
  }

  @Override
  public void settleRegion(
      RegionItemsServiceSettleRegionRequest request,
      StreamObserver<RegionItemsServiceSettleRegionResponse> reply) {
    handle(RegionItemsServiceGrpc.getSettleRegionMethod(), reply, () -> items.settle(request));
  }

  private <T> void handle(
      MethodDescriptor<?, T> method, StreamObserver<T> reply, Supplier<T> work) {
    handle(method, reply, work, reply::onNext);
  }

  private <T> void handle(
      MethodDescriptor<?, T> method, StreamObserver<T> reply, Supplier<T> work, Consumer<T> send) {
    T value;
    try {
      access.requireCaller(method.getFullMethodName());
      value = work.get();
    } catch (StatusRuntimeException refused) {
      reply.onError(Status.fromCode(refused.getStatus().getCode()).asRuntimeException());
      return;
    } catch (IllegalArgumentException invalid) {
      reply.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    } catch (RuntimeException unknown) {
      reply.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    send.accept(value);
    reply.onCompleted();
  }
}
