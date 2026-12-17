package net.firedevops.firemud.worldmanagement.config;

import io.grpc.BindableService;
import java.util.Map;
import java.util.Set;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeFamilyCatalogReadGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldRuntimeFamilyCatalogReadServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile(RunOwnedRuntimeCatalogTransport.PROFILE)
@ConditionalOnExpression(RunOwnedRuntimeCatalogTransport.ENABLED)
class RunOwnedWorldCatalogConfiguration {
  @Bean
  BindableService runOwnedWorldCatalog(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      @Value("${SERVICE_SCHEMA:public}") String schema,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    var owner = new WorldRuntimeFamilyCatalogRepository(dsl, transactions, schema, namespace);
    return RunOwnedRuntimeCatalogTransport.bind(
        new WorldRuntimeFamilyCatalogReadGrpcService(owner, namespace), namespace);
  }

  @Bean
  @GlobalServerInterceptor
  RunOwnedRuntimeCatalogTransport runOwnedWorldCatalogAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwt,
      GrpcAuthProperties auth,
      Environment environment,
      ObjectProvider<RunOwnedCanonicalWorldLaunchEvidenceProvider> fixtureEvidence,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    var installedLifecycle =
        environment.matchesProfiles(
                "installed-play-kind & run-owned-kind-world-installation & !production")
            && fixtureEvidence.stream()
                .anyMatch(RunOwnedCanonicalWorldLaunchEvidenceProvider::isEnabled);
    return new RunOwnedRuntimeCatalogTransport(
        jwt,
        Set.copyOf(auth.getPublicMethods()),
        WorldRuntimeFamilyCatalogReadServiceGrpc.getReadWorldRuntimeFamilyCatalogMethod()
            .getFullMethodName(),
        namespace,
        installedLifecycle
            ? Map.of(
                WorldManagementServiceGrpc.getPrepareWorldInstanceMethod().getFullMethodName(),
                "game-session-service",
                WorldManagementServiceGrpc.getActivatePreparedWorldInstanceMethod()
                    .getFullMethodName(),
                "game-session-service")
            : Map.of());
  }
}
