package net.firedevops.firemud.gamesession.region;

import io.grpc.Deadline;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchRequest;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchResponse;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;

public interface RegionCalls {
  PlanMovesResponse plan(PlanMovesRequest request, Deadline deadline);

  ApplyMoveBatchResponse apply(
      ApplyMoveBatchRequest request, Deadline deadline, boolean recovering);

  SettleRegionResponse settle(SettleRegionRequest request, Deadline deadline);

  ApplyItemBatchResponse applyItems(
      ApplyItemBatchRequest request, Deadline deadline, boolean recovering);

  RegionItemsServiceSettleRegionResponse settleItems(
      RegionItemsServiceSettleRegionRequest request, Deadline deadline);
}
