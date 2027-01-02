package net.firedevops.firemud.gamelogic.region;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcReconnects;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.PrivateMethodAccess;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

/**
 * One private registration for all regional requests. Never publish the handler on the ordinary
 * server.
 */
public class RegionalPlanningConfiguration {
  private static final int PLANNING_PORT = FirstWalkPorts.GAME_LOGIC_REGION_PLANNING;
  private static final int WORLD_PORT = FirstWalkPorts.WORLD_REGION_MOVES;

  @Bean(destroyMethod = "shutdownNow")
  ManagedChannel planningWorldChannel(FirstWalkWorkload workload) throws IOException {
    var channel =
        workload
            .channels()
            .buildNonRetryingChannel(
                FirstWalkWorkload.endpoint("world-management-service", WORLD_PORT),
                WORLD_PORT,
                workload.tls(),
                false);
    return GrpcReconnects.capWait(channel);
  }

  @Bean(destroyMethod = "shutdownNow")
  ManagedChannel planningEntityChannel(FirstWalkWorkload workload) throws IOException {
    int port = FirstWalkPorts.ENTITY_REGION_LOOK;
    var channel =
        workload
            .channels()
            .buildNonRetryingChannel(
                FirstWalkWorkload.endpoint("entity-management-service", port),
                port,
                workload.tls(),
                false);
    return GrpcReconnects.capWait(channel);
  }

  @Bean(destroyMethod = "shutdownNow")
  Server planningListener(
      FirstWalkWorkload workload,
      @Qualifier("planningWorldChannel") ManagedChannel world,
      @Qualifier("planningEntityChannel") ManagedChannel entity,
      RegionPlanningRpc.RegionLook look,
      @Value("${firemud.movement.step-delay-ms:1000}") long delay)
      throws IOException {
    if (delay < 0) throw new IllegalArgumentException("Negative step delay");
    var planner = new MovePlanner(world, entity, FirstWalkWorkload.NAMESPACE, region -> delay);
    var access =
        new PrivateMethodAccess(
            Map.of(
                PrivateMethodAccess.workload(FirstWalkWorkload.NAMESPACE, "game-session-service"),
                Set.of(
                    RegionPlanningServiceGrpc.getPlanMovesMethod().getFullMethodName(),
                    RegionPlanningServiceGrpc.getResolveInventoryMethod().getFullMethodName(),
                    RegionPlanningServiceGrpc.getResolveRegionLookMethod().getFullMethodName(),
                    RegionPlanningServiceGrpc.getResolveRegionLooksMethod().getFullMethodName())));
    var rpc =
        new RegionPlanningRpc(FirstWalkWorkload.NAMESPACE, access::requireCaller, planner, look);
    var policy = GrpcRequestBytePolicy.ordinary();
    var factory =
        new BoundedGrpcServerFactory(
            workload.address(PLANNING_PORT),
            List.of(),
            workload.keys(),
            workload.trust(),
            TlsServerCredentials.ClientAuth.REQUIRE,
            policy,
            policy.transportMaximumBytes());
    factory.addService(
        ServerInterceptors.interceptForward(
            access.bind(rpc.bindService()),
            workload.tracing(),
            workload.logging(),
            workload.metrics()));
    return factory.createServer();
  }
}
