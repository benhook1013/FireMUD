package net.firedevops.firemud.automationscripting.config;

import io.grpc.BindableService;
import java.util.Set;
import net.firedevops.firemud.automationscripting.runtimecatalog.AutomationRuntimeFamilyCatalogReadGrpcService;
import net.firedevops.firemud.automationscripting.runtimecatalog.AutomationRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.automationscripting.v1.AutomationRuntimeFamilyCatalogReadServiceGrpc;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile(RunOwnedRuntimeCatalogTransport.PROFILE)
@ConditionalOnExpression(RunOwnedRuntimeCatalogTransport.ENABLED)
class RunOwnedAutomationCatalogConfiguration {
  @Bean
  BindableService runOwnedAutomationCatalog(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      @Value("${SERVICE_SCHEMA:public}") String schema,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    var owner = new AutomationRuntimeFamilyCatalogRepository(dsl, transactions, schema, namespace);
    return RunOwnedRuntimeCatalogTransport.bind(
        new AutomationRuntimeFamilyCatalogReadGrpcService(owner, namespace), namespace);
  }

  @Bean
  @GlobalServerInterceptor
  RunOwnedRuntimeCatalogTransport runOwnedAutomationCatalogAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwt,
      GrpcAuthProperties auth,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return new RunOwnedRuntimeCatalogTransport(
        jwt,
        Set.copyOf(auth.getPublicMethods()),
        AutomationRuntimeFamilyCatalogReadServiceGrpc.getReadAutomationRuntimeFamilyCatalogMethod()
            .getFullMethodName(),
        namespace);
  }
}
