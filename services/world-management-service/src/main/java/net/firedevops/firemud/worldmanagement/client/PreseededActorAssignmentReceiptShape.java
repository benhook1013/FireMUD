package net.firedevops.firemud.worldmanagement.client;

import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptResponse;

/** World placement uses the same closed receipt response shape as installed LOOK. */
public final class PreseededActorAssignmentReceiptShape {
  private PreseededActorAssignmentReceiptShape() {}

  public static boolean matches(
      ReadPreseededActorAssignmentReceiptRequest request,
      ReadPreseededActorAssignmentReceiptResponse response) {
    return net.firedevops.firemud.common.entity.PreseededActorAssignmentReceiptShape.matches(
        request, response);
  }
}
