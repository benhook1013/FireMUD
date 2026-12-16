package net.firedevops.firemud.common.runtimecatalog;

import io.grpc.BindableService;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;

/** Authenticates the catalog and explicitly allowed owner RPCs of a disposable installation. */
public final class RunOwnedRuntimeCatalogTransport extends AuthTokenInterceptor {
  public static final String PROFILE = "run-owned-kind-runtime-catalog & !prod";
  public static final String ENABLED =
      "${firemud.smoke.kind-runtime-catalog.enabled:false}"
          + " and ${firemud.auth.grpc.interceptor-enabled:true}";
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private final String catalogMethod;
  private final Map<String, String> ownerMethods;

  public RunOwnedRuntimeCatalogTransport(
      JwtUtil jwt, Set<String> ordinaryMethods, String method, String namespace) {
    this(jwt, ordinaryMethods, method, namespace, Map.of());
  }

  public RunOwnedRuntimeCatalogTransport(
      JwtUtil jwt,
      Set<String> ordinaryMethods,
      String method,
      String namespace,
      Map<String, String> ownerMethods) {
    super(jwt, fixtureMethods(ordinaryMethods, method, ownerMethods.keySet()));
    requireFixtureNamespace(namespace);
    this.catalogMethod = method;
    this.ownerMethods = Map.copyOf(ownerMethods);
    if (ownerMethods.containsKey(method)
        || !GrpcPeerIdentity.ALLOWED_SERVICE_NAMES.containsAll(ownerMethods.values())) {
      throw new IllegalArgumentException("Exact fixture owner method peers are required");
    }
  }

  public static BindableService bind(BindableService receiver, String namespace) {
    requireFixtureNamespace(namespace);
    return () -> ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor());
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    String calledMethod = call.getMethodDescriptor().getFullMethodName();
    String expectedOwner = ownerMethods.get(calledMethod);
    if (!catalogMethod.equals(calledMethod) && expectedOwner == null) {
      return super.interceptCall(call, headers, next);
    }
    if (headers.containsKey(AUTHORIZATION)) {
      return refuse(
          call,
          Status.PERMISSION_DENIED,
          expectedOwner == null
              ? "Exact fixture Game Session workload required without caller context"
              : "Fixture owner calls require workload-only context");
    }
    var peer =
        GrpcPeerIdentity.fromSslSession(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
    if (expectedOwner != null) {
      if (peer.isEmpty()) {
        return refuse(
            call, Status.UNAUTHENTICATED, "Authenticated fixture owner workload required");
      }
      if (!("spiffe://firemud/ns/dev/sa/" + expectedOwner).equals(peer.orElseThrow().uri())) {
        return refuse(call, Status.PERMISSION_DENIED, "Exact fixture owner workload required");
      }
      return super.interceptCall(call, headers, next);
    }
    var refusal = RuntimeFamilyCatalogReadGuard.refuseBeforeDecode(peer.orElse(null), "dev");
    if (refusal.isPresent()) {
      return refuse(
          call,
          refusal.orElseThrow().status(),
          "Exact fixture Game Session workload required without caller context");
    }
    return super.interceptCall(call, headers, next);
  }

  private static Set<String> fixtureMethods(
      Set<String> ordinaryMethods, String catalogMethod, Set<String> ownerMethods) {
    var methods = new HashSet<>(ordinaryMethods);
    methods.add(catalogMethod);
    methods.addAll(ownerMethods);
    return methods;
  }

  private static void requireFixtureNamespace(String namespace) {
    if (!"dev".equals(namespace)) {
      throw new IllegalArgumentException("Run-owned catalog transport requires the dev namespace");
    }
  }

  private static <ReqT, RespT> ServerCall.Listener<ReqT> refuse(
      ServerCall<ReqT, RespT> call, Status status, String description) {
    call.close(status.withDescription(description), new Metadata());
    return new ServerCall.Listener<>() {};
  }
}
