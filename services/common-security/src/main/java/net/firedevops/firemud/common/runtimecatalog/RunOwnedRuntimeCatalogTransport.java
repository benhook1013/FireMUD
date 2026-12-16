package net.firedevops.firemud.common.runtimecatalog;

import io.grpc.BindableService;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import java.util.HashSet;
import java.util.Set;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;

/** Authenticates the one catalog RPC of an explicitly enabled disposable installation. */
public final class RunOwnedRuntimeCatalogTransport extends AuthTokenInterceptor {
  public static final String PROFILE = "run-owned-kind-runtime-catalog & !prod";
  public static final String ENABLED =
      "${firemud.smoke.kind-runtime-catalog.enabled:false}"
          + " and ${firemud.auth.grpc.interceptor-enabled:true}";
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private final String method;

  public RunOwnedRuntimeCatalogTransport(
      JwtUtil jwt, Set<String> ordinaryMethods, String method, String namespace) {
    super(jwt, catalogMethod(ordinaryMethods, method));
    requireFixtureNamespace(namespace);
    this.method = method;
  }

  public static BindableService bind(BindableService receiver, String namespace) {
    requireFixtureNamespace(namespace);
    return () -> ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor());
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    if (!method.equals(call.getMethodDescriptor().getFullMethodName())) {
      return super.interceptCall(call, headers, next);
    }
    if (headers.containsKey(AUTHORIZATION)) {
      return refuse(call, Status.PERMISSION_DENIED);
    }
    var peer =
        GrpcPeerIdentity.fromSslSession(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
    var refusal = RuntimeFamilyCatalogReadGuard.refuseBeforeDecode(peer.orElse(null), "dev");
    if (refusal.isPresent()) {
      return refuse(call, refusal.orElseThrow().status());
    }
    return super.interceptCall(call, headers, next);
  }

  private static Set<String> catalogMethod(Set<String> ordinaryMethods, String method) {
    var methods = new HashSet<>(ordinaryMethods);
    methods.add(method);
    return methods;
  }

  private static void requireFixtureNamespace(String namespace) {
    if (!"dev".equals(namespace)) {
      throw new IllegalArgumentException("Run-owned catalog transport requires the dev namespace");
    }
  }

  private static <ReqT, RespT> ServerCall.Listener<ReqT> refuse(
      ServerCall<ReqT, RespT> call, Status status) {
    call.close(
        status.withDescription(
            "Exact fixture Game Session workload required without caller context"),
        new Metadata());
    return new ServerCall.Listener<>() {};
  }
}
