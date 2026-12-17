package net.firedevops.firemud.gamesession.config;

import java.util.UUID;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import net.firedevops.firemud.gamesession.client.AutomationRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.EntityRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.SocialRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.WorldRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.data.RunOwnedRuntimeCatalogCapture;
import net.firedevops.firemud.gamesession.data.RunOwnedRuntimeCatalogOutput;
import net.firedevops.firemud.gamesession.repository.GameSessionRuntimeFamilyCatalogRepository;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit disposable-fixture producer for the installer. */
@Configuration(proxyBeanMethods = false)
@Profile(RunOwnedRuntimeCatalogTransport.PROFILE)
@ConditionalOnProperty(
    prefix = "firemud.smoke.kind-runtime-catalog",
    name = "capture-enabled",
    havingValue = "true")
public class RunOwnedRuntimeCatalogCaptureConfiguration {
  @Bean
  ApplicationRunner runOwnedRuntimeCatalogCaptureRunner(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      DSLContext dsl,
      @Qualifier("transactionManager") PlatformTransactionManager transactions,
      @Value("${SERVICE_SCHEMA:public}") String schema,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${firemud.smoke.kind-runtime-catalog.capture-request-id:}") String requestText) {
    if (!"dev".equals(namespace)) {
      throw new IllegalArgumentException("Run-owned runtime catalog capture requires dev");
    }
    UUID requestId = UUID.fromString(requestText);
    if (!requestId.toString().equals(requestText) || new UUID(0, 0).equals(requestId)) {
      throw new IllegalArgumentException("A canonical non-nil catalog read request ID is required");
    }
    var local = new GameSessionRuntimeFamilyCatalogRepository(dsl, transactions, schema, namespace);
    return args -> {
      RunOwnedRuntimeCatalogCapture.Capture captured;
      try (var world = new WorldRuntimeFamilyCatalogClient(endpoints, tls, channels, namespace);
          var entity = new EntityRuntimeFamilyCatalogClient(endpoints, tls, channels, namespace);
          var automation =
              new AutomationRuntimeFamilyCatalogClient(endpoints, tls, channels, namespace);
          var social = new SocialRuntimeFamilyCatalogClient(endpoints, tls, channels, namespace)) {
        world.init();
        entity.init();
        automation.init();
        social.init();
        captured =
            new RunOwnedRuntimeCatalogCapture(world, entity, automation, social, local)
                .capture(requestId);
      }
      RunOwnedRuntimeCatalogOutput.publish(requestId, captured);
    };
  }
}
