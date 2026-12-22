package net.firedevops.firemud.socialgroups.config;

import io.grpc.BindableService;
import java.util.Set;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.socialgroups.runtimecatalog.SocialRuntimeFamilyCatalogReadGrpcService;
import net.firedevops.firemud.socialgroups.runtimecatalog.SocialRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.socialgroups.v1.SocialRuntimeFamilyCatalogReadServiceGrpc;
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
class RunOwnedSocialCatalogConfiguration {
  @Bean
  BindableService runOwnedSocialCatalog(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      @Value("${SERVICE_SCHEMA:public}") String schema,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    var owner = new SocialRuntimeFamilyCatalogRepository(dsl, transactions, schema, namespace);
    return RunOwnedRuntimeCatalogTransport.bind(
        new SocialRuntimeFamilyCatalogReadGrpcService(owner, namespace), namespace);
  }

  @Bean
  @GlobalServerInterceptor
  RunOwnedRuntimeCatalogTransport runOwnedSocialCatalogAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwt,
      GrpcAuthProperties auth,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return new RunOwnedRuntimeCatalogTransport(
        jwt,
        Set.copyOf(auth.getPublicMethods()),
        SocialRuntimeFamilyCatalogReadServiceGrpc.getReadSocialRuntimeFamilyCatalogMethod()
            .getFullMethodName(),
        namespace);
  }
}
