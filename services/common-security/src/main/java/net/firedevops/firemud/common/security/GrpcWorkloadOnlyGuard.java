package net.firedevops.firemud.common.security;

import io.grpc.Status;
import java.util.Optional;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;

/** Authorizes an exact certificate-bound workload caller with the RPC's expected caller context. */
public final class GrpcWorkloadOnlyGuard {
  private GrpcWorkloadOnlyGuard() {}

  public static Optional<Status> refusal(
      GrpcPeerIdentity peer, String expectedService, String expectedNamespace) {
    if (peer == null) {
      return Optional.of(Status.UNAUTHENTICATED);
    }
    if (!peer.isService(expectedService)
        || !peer.isInNamespace(expectedNamespace)
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()) {
      return Optional.of(Status.PERMISSION_DENIED);
    }
    return Optional.empty();
  }

  /** Requires a matching internal credential as well as the independently authenticated peer. */
  public static Optional<Status> internalRefusal(
      GrpcPeerIdentity peer, String expectedService, String expectedNamespace) {
    if (peer == null) {
      return Optional.of(Status.UNAUTHENTICATED);
    }
    if (!peer.isService(expectedService)
        || !peer.isInNamespace(expectedNamespace)
        || !SessionContext.isInternalService()
        || !expectedService.equals(SessionContext.getServiceName())
        || SessionContext.hasAuthenticatedCallerContext()) {
      return Optional.of(Status.PERMISSION_DENIED);
    }
    return Optional.empty();
  }
}
