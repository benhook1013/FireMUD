package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;

/** Method-bound workload role check at the closed private listener, before decoding owner input. */
final class OrdinaryDevGdsReadRoleGuard implements ServerInterceptor {
  private final Set<String> peers;

  OrdinaryDevGdsReadRoleGuard(String... services) {
    peers =
        Arrays.stream(services)
            .map(service -> "spiffe://firemud/ns/" + DevOperatorAction.NAMESPACE + "/sa/" + service)
            .collect(Collectors.toUnmodifiableSet());
  }

  @Override
  public <Q, R> ServerCall.Listener<Q> interceptCall(
      ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null || !peers.contains(peer.uri())) {
      call.close(Status.PERMISSION_DENIED, new Metadata());
      return new ServerCall.Listener<>() {};
    }
    return next.startCall(call, headers);
  }
}
