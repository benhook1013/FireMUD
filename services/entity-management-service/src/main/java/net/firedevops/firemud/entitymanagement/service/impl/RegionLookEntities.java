package net.firedevops.firemud.entitymanagement.service.impl;

import io.grpc.Status;
import java.util.Objects;
import net.firedevops.firemud.entitymanagement.items.ItemReads;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import org.jooq.DSLContext;

/** One snapshot of the admitted ordinary actor and all possible ground sources. */
public final class RegionLookEntities {
  private final DSLContext dsl;

  public RegionLookEntities(DSLContext dsl) {
    this.dsl = ItemReads.timed(Objects.requireNonNull(dsl));
  }

  public ReadLookEntitiesResponse read(ReadLookEntitiesRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty()) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    return ItemReads.ground(dsl, request.getRead());
  }

  public ReadLookContentsResponse readAll(ReadLookContentsRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty()) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    return ItemReads.ground(dsl, request.getReadsList());
  }
}
