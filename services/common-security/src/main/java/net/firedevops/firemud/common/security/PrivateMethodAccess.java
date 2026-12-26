package net.firedevops.firemud.common.security;

import com.google.protobuf.Any;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.shared.v1.ErrorDetail;

/**
 * Exact workload grants for one private mTLS listener. Bind the complete set of services together
 * before registering them. Only the resulting handlers can establish this listener's caller.
 */
public final class PrivateMethodAccess {
  private record AuthorizedCall(GrpcPeerIdentity peer, String method) {}

  private final Context.Key<AuthorizedCall> authorized = Context.key("private-method-caller");
  private final Map<GrpcPeerIdentity, Set<String>> methodsByCaller;

  public PrivateMethodAccess(Map<GrpcPeerIdentity, Set<String>> methodsByCaller) {
    this.methodsByCaller =
        methodsByCaller.entrySet().stream()
            .collect(
                Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> Set.copyOf(e.getValue())));
    if (this.methodsByCaller.isEmpty()
        || this.methodsByCaller.values().stream().anyMatch(Set::isEmpty)) {
      throw new IllegalArgumentException("Every private caller needs an explicit method grant");
    }
  }

  public static GrpcPeerIdentity workload(String namespace, String service) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service);
  }

  public ServerServiceDefinition bind(ServerServiceDefinition service) {
    return bind(List.of(service)).getFirst();
  }

  public List<ServerServiceDefinition> bind(List<ServerServiceDefinition> services) {
    var definitions = List.copyOf(services);
    var names = new HashSet<String>();
    var registered = new HashSet<String>();
    for (var service : definitions) {
      // gRPC replaces an earlier service with the same name, even for disjoint methods.
      if (!names.add(service.getServiceDescriptor().getName())) {
        throw new IllegalArgumentException("Duplicate private service registration");
      }
      for (var method : service.getMethods()) {
        registered.add(method.getMethodDescriptor().getFullMethodName());
      }
    }
    var granted = new HashSet<String>();
    methodsByCaller.values().forEach(granted::addAll);
    if (!registered.equals(granted)) {
      throw new IllegalArgumentException(
          "Private caller grants must cover exactly the registered RPCs");
    }
    ServerInterceptor interceptor = this::interceptCall;
    return definitions.stream()
        .map(service -> ServerInterceptors.interceptForward(service, interceptor))
        .toList();
  }

  /** Require the assertion for this handler, even if invoked directly or under another RPC. */
  public GrpcPeerIdentity requireCaller(String fullMethodName) {
    var current = authorized.get();
    if (current == null) throw refusal(Status.Code.UNAUTHENTICATED);
    if (!current.method().equals(fullMethodName) || hasSession()) {
      throw refusal(Status.Code.PERMISSION_DENIED);
    }
    return current.peer();
  }

  private <Q, R> ServerCall.Listener<Q> interceptCall(
      ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
    var peer =
        GrpcPeerIdentity.fromSslSession(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
            .orElse(null);
    String method = call.getMethodDescriptor().getFullMethodName();
    if (peer == null
        || !methodsByCaller.getOrDefault(peer, Set.of()).contains(method)
        || hasSession()) {
      var denied =
          refusal(peer == null ? Status.Code.UNAUTHENTICATED : Status.Code.PERMISSION_DENIED);
      call.close(denied.getStatus(), denied.getTrailers());
      return new ServerCall.Listener<>() {};
    }
    return Contexts.interceptCall(
        Context.current()
            .withValue(authorized, new AuthorizedCall(peer, method))
            .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer),
        call,
        headers,
        next);
  }

  private static boolean hasSession() {
    return SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null;
  }

  private static StatusRuntimeException refusal(Status.Code code) {
    String message = "Private RPC refused";
    return StatusProto.toStatusRuntimeException(
        com.google.rpc.Status.newBuilder()
            .setCode(code.value())
            .setMessage(message)
            .addDetails(
                Any.pack(ErrorDetail.newBuilder().setCode(code.name()).setMessage(message).build()))
            .build());
  }
}
