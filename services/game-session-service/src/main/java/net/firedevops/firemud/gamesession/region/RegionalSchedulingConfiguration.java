package net.firedevops.firemud.gamesession.region;

import java.io.IOException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.redis.CoordinationRedis;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.RegionalLeaseOwner;
import net.firedevops.firemud.gamesession.service.impl.TickScheduler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Import only from the first-walk cutover, after removing the numeric scheduler. */
@EnableConfigurationProperties(RegionSettings.class)
public class RegionalSchedulingConfiguration {
  // The scheduler renews every third of the lease, and a later PLAY only reads what is left. Even
  // after one missed renewal, that must cover PLAY's longest step.
  static final long MIN_LEASE_MILLIS = 3 * OperationDeadline.FINAL_ADMISSION_MAX_MILLIS;

  static void requireLeaseCoversPlay(RegionSettings settings) {
    if (settings.leaseMs() < MIN_LEASE_MILLIS) {
      throw new IllegalArgumentException(
          "firemud.regions.lease-ms must be at least " + MIN_LEASE_MILLIS + " ms");
    }
  }

  @Bean
  static BeanFactoryPostProcessor rejectConcurrentEngines() {
    return factory -> {
      if (factory.getBeanNamesForType(TickScheduler.class, false, false).length != 0) {
        throw new IllegalStateException(
            "Cannot start both the numeric and regional tick schedulers");
      }
    };
  }

  @Bean
  RegionalLeaseOwner regionalLeaseOwner(
      @CoordinationRedis StringRedisTemplate redis,
      @Qualifier("regionRecovery") RegionCommands.Recovery recovery)
      throws IOException {
    return new RegionalLeaseOwner(redis, recovery);
  }

  @Bean
  RegionGrpcCalls regionCalls(FirstWalkWorkload workload) throws IOException {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameLogicService(
        FirstWalkWorkload.endpoint(
            "game-logic-service", FirstWalkPorts.GAME_LOGIC_REGION_PLANNING));
    endpoints.setEntityManagementService(
        FirstWalkWorkload.endpoint("entity-management-service", FirstWalkPorts.ENTITY_REGION_LOOK));
    endpoints.setWorldManagementService(
        FirstWalkWorkload.endpoint("world-management-service", FirstWalkPorts.WORLD_REGION_MOVES));
    return new RegionGrpcCalls(
        endpoints, workload.tls(), workload.channels(), FirstWalkWorkload.NAMESPACE);
  }

  @Bean(destroyMethod = "close")
  RegionScheduler regionScheduler(
      @Qualifier("regionCommands") RegionCommands commands,
      @Qualifier("regionRecovery") RegionCommands.Recovery recovery,
      RegionalLeaseOwner leases,
      RegionRoster roster,
      RegionSessions sessions,
      RegionCalls calls,
      RegionSettings settings) {
    requireLeaseCoversPlay(settings);
    var scheduler = new RegionScheduler(commands, recovery, leases, sessions, calls, settings);
    leases.onTransferRequest((region, epoch) -> {
      // A prior process may have stopped between PLAY admission and the first command row.
      roster.assigned(region, epoch);
      scheduler.requestDiscovery(region, epoch);
    });
    return scheduler;
  }
}
