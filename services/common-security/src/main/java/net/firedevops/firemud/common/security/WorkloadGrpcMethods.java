package net.firedevops.firemud.common.security;

import io.grpc.MethodDescriptor;
import io.grpc.ServiceDescriptor;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Methods that a default-off receiver registers together with its own peer authentication. They
 * carry no caller token, so the shared token interceptor passes them only while that receiver is
 * on.
 */
public record WorkloadGrpcMethods(Set<String> fullMethodNames) {
  public WorkloadGrpcMethods {
    fullMethodNames = Set.copyOf(fullMethodNames);
  }

  public static WorkloadGrpcMethods ofServices(ServiceDescriptor... services) {
    return new WorkloadGrpcMethods(
        Stream.of(services)
            .flatMap(service -> service.getMethods().stream())
            .map(MethodDescriptor::getFullMethodName)
            .collect(Collectors.toUnmodifiableSet()));
  }

  /** The configured public methods plus those of every active workload receiver. */
  public static Set<String> tokenless(
      GrpcAuthProperties properties, ObjectProvider<WorkloadGrpcMethods> receivers) {
    var methods = new HashSet<>(properties.getPublicMethods());
    receivers.orderedStream().forEach(receiver -> methods.addAll(receiver.fullMethodNames()));
    return Set.copyOf(methods);
  }
}
