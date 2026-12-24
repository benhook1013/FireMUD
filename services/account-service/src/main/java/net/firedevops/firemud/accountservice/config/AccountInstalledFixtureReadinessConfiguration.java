package net.firedevops.firemud.accountservice.config;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import java.nio.file.Path;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureScope;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;

/** Run-owned fixture registration on the Account workload listener. */
@Configuration(proxyBeanMethods = false)
@Profile(AccountInstalledFixtureReadiness.PROFILE)
@Import(AccountSignerReadinessComponents.class)
@ConditionalOnProperty(
    name = {
      AccountInstalledFixtureReadiness.ENABLED,
      "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
      "firemud.account.jwt-signer.materialization.enabled"
    },
    havingValue = "true")
@ConditionalOnProperty(
    name = PreV1GateWaivers.PROPERTY,
    havingValue = "false",
    matchIfMissing = true)
class AccountInstalledFixtureReadinessConfiguration {
  AccountInstalledFixtureReadinessConfiguration(Environment environment) {
    CommonSecurityAutoConfiguration.requireInstalledAccountSignerFixture(environment);
  }

  @Bean
  AccountInstalledFixtureScope accountInstalledFixtureScope(
      AccountJwtJwksApiBinding api,
      AccountJwtSignerMaterializerTrustBinding materializer,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${spring.grpc.server.ssl.enabled:false}") boolean tls,
      @Value("${spring.grpc.server.ssl.client-auth:NONE}") String clientAuth,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH:}") String capability,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_SHA256:}") String capabilitySha256,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${FIREMUD_SMOKE_COMPOSE_PROJECT_NAME:}") String project) {
    if (!tls
        || !"REQUIRE".equalsIgnoreCase(clientAuth)
        || capability.isBlank()
        || runId.isBlank()
        || project.isBlank()) {
      throw new IllegalStateException("Installed Account fixture requires the run and mTLS");
    }
    return new AccountInstalledFixtureScope(
        api, materializer, namespace, runId, project, Path.of(capability), capabilitySha256);
  }

  @Bean
  @GlobalServerInterceptor
  @ConditionalOnProperty(
      prefix = "firemud.auth.grpc",
      name = "interceptor-enabled",
      havingValue = "true",
      matchIfMissing = true)
  AuthTokenInterceptor accountInstalledFixtureGrpcAuthentication(
      @Qualifier("jwtUtil") JwtUtil jwt,
      GrpcAuthProperties auth,
      ObjectProvider<WorkloadGrpcMethods> workloadMethods,
      AccountInstalledFixtureReadiness fixture) {
    var peers = new AccountSignerReadinessPeerInterceptor(fixture);
    return new AuthTokenInterceptor(jwt, WorkloadGrpcMethods.tokenless(auth, workloadMethods)) {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        return AccountSignerReadinessPeerInterceptor.protects(
                call.getMethodDescriptor().getFullMethodName())
            ? peers.interceptCall(call, headers, next)
            : super.interceptCall(call, headers, next);
      }
    };
  }
}
