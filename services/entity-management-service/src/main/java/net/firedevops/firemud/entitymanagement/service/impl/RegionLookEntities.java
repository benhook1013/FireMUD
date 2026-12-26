package net.firedevops.firemud.entitymanagement.service.impl;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import java.util.Objects;
import net.firedevops.firemud.entitymanagement.items.ItemReads;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import org.jooq.DSLContext;

/** One snapshot of the admitted ordinary actor and all possible ground sources. */
public final class RegionLookEntities {
  private final DSLContext dsl;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected DSLContext is a shared service dependency")
  public RegionLookEntities(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  public ReadLookEntitiesResponse read(ReadLookEntitiesRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty()) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    return ItemReads.ground(dsl, request.getRead());
  }
}
