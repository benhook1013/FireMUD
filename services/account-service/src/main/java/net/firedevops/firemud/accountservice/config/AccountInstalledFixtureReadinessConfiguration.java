package net.firedevops.firemud.accountservice.config;

import io.grpc.BindableService;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.account.v1.AccountFixtureJwtReadinessReceiverServiceGrpc;
import net.firedevops.firemud.account.v1.AccountJwtReadinessProbeOwnerServiceGrpc;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.service.session.AccountFixtureGameSessionReadinessClient;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness.LocalPod;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness.Run;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksTrustedSource;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessProbeService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Run-owned fixture registration on the Account workload listener. */
@Configuration(proxyBeanMethods = false)
@Profile("!isolated-checkout-receiving")
@ConditionalOnProperty(
    name = {
      AccountInstalledFixtureReadiness.ENABLED,
      "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
      PreV1GateWaivers.PROPERTY,
      "firemud.account.jwt-signer.materialization.enabled"
    },
    havingValue = "true")
class AccountInstalledFixtureReadinessConfiguration {
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private static final Map<String, String> FIXTURE_PEERS =
      Map.of(
          AccountFixtureJwtReadinessReceiverServiceGrpc.getReceiveOwnPodReadinessProbeMethod()
              .getFullMethodName(),
          "account-service",
          AccountJwtReadinessProbeOwnerServiceGrpc.getGetCurrentReadinessProbeOwnerMethod()
              .getFullMethodName(),
          "game-session-service",
          AccountJwtReadinessProbeOwnerServiceGrpc.getGetCurrentReadinessReceiverMetadataMethod()
              .getFullMethodName(),
          "game-session-service");

  @Bean
  AccountInstalledFixtureReadiness accountInstalledFixtureReadiness(
      PreV1GateWaivers waivers,
      AccountJwtReadinessProbeService probes,
      AccountJwtReadinessProbeRepository repository,
      AccountJwtValidatorInventorySource inventory,
      AccountJwtJwksTrustedSource jwks,
      AccountJwtSignerMaterializerTrustBinding materializer,
      AccountJwtReadinessTrustBinding readiness,
      @Qualifier("transactionManager") PlatformTransactionManager transactions,
      ApplicationAvailability availability,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_KIND_POD_UID:}") String podUid,
      @Value("${FIREMUD_KIND_POD_IP:}") String podIp,
      @Value("${spring.grpc.server.port:6565}") int port,
      @Value("${spring.grpc.server.ssl.enabled:false}") boolean tls,
      @Value("${spring.grpc.server.ssl.client-auth:NONE}") String clientAuth,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH:}") String capability,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${FIREMUD_SMOKE_COMPOSE_PROJECT_NAME:}") String project,
      @Value("${FIREMUD_GRPC_CERT_CHAIN_PATH:}") String certificate,
      @Value("${FIREMUD_GRPC_PRIVATE_KEY_PATH:}") String privateKey,
      @Value("${FIREMUD_GRPC_CA_CERT_PATH:}") String ca)
      throws IOException, GeneralSecurityException {
    if (!tls
        || !"REQUIRE".equalsIgnoreCase(clientAuth)
        || capability.isBlank()
        || runId.isBlank()
        || project.isBlank()) {
      throw new IllegalStateException("Installed signer readiness requires the run and mTLS");
    }
    return new AccountInstalledFixtureReadiness(
        waivers,
        probes,
        repository,
        inventory,
        jwks,
        materializer,
        readiness,
        new TransactionTemplate(transactions),
        new LocalPod(namespace, podUid, podIp, port),
        new Run(runId, project, Path.of(capability)),
        () -> availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC,
        Path.of(certificate),
        Path.of(privateKey),
        Path.of(ca),
        1);
  }

  @Bean
  BindableService accountInstalledReadinessOwnReceiver(
      AccountInstalledFixtureReadiness fixture, AccountJwtJwksApiBinding api) {
    return fixture.ownReceiver(api);
  }

  @Bean
  BindableService accountInstalledReadinessDeliveryReceiver(
      AccountInstalledFixtureReadiness fixture) {
    return fixture.deliveryReceiver();
  }

  @Bean
  BindableService accountInstalledReadinessOwnerReceiver(
      PreV1GateWaivers waivers,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      AccountJwtReadinessProbeService probes,
      AccountJwtValidatorInventorySource inventory,
      AccountJwtJwksTrustedSource jwks,
      AccountJwtSignerMaterializerTrustBinding materializer,
      AccountJwtJwksApiBinding api) {
    return AccountFixtureGameSessionReadinessClient.explicitOwnerRegistration(
        waivers, namespace, probes, inventory, jwks, materializer, api);
  }

  @Bean(destroyMethod = "shutdownNow")
  ScheduledExecutorService accountInstalledReadinessPlanSchedule(
      AccountInstalledFixtureReadiness fixture) {
    var executor =
        Executors.newSingleThreadScheduledExecutor(task -> {
          var thread = new Thread(task, "account-installed-signer-readiness");
          thread.setDaemon(true);
          return thread;
        });
    executor.scheduleWithFixedDelay(fixture::maintainPlan, 10, 5, TimeUnit.SECONDS);
    return executor;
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
      AccountInstalledFixtureReadiness fixture,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return new AuthTokenInterceptor(jwt, Set.copyOf(auth.getPublicMethods())) {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        String method = call.getMethodDescriptor().getFullMethodName();
        if (AccountInstalledFixtureReadiness.DELIVERY_METHOD.equals(method)) {
          if (!headers.containsKey(AUTHORIZATION)) {
            // This method has its own listener-port and exact harness URI/SPKI interceptor.
            return next.startCall(call, headers);
          }
          call.close(Status.PERMISSION_DENIED, new Metadata());
          return new ServerCall.Listener<>() {};
        }
        String service = FIXTURE_PEERS.get(method);
        if (service == null) {
          return super.interceptCall(call, headers, next);
        }
        try {
          fixture.requireServing();
          String expected = "spiffe://firemud/ns/" + namespace + "/sa/" + service;
          var peer =
              GrpcPeerIdentity.fromSslSession(
                  call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
          if (!headers.containsKey(AUTHORIZATION)
              && peer.filter(value -> expected.equals(value.uri())).isPresent()) {
            return next.startCall(call, headers);
          }
        } catch (RuntimeException refused) {
          // Readiness and transport credentials must both be current.
        }
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
    };
  }
}
