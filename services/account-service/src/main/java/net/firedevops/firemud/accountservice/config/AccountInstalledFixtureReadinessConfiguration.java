package net.firedevops.firemud.accountservice.config;

import io.grpc.BindableService;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.io.IOException;
import java.net.InetSocketAddress;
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
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureScope;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksTrustedSource;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessProbeService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource.InventoryUnavailableException;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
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
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Run-owned fixture registration on the Account workload listener. */
@Configuration(proxyBeanMethods = false)
@Profile(AccountInstalledFixtureReadiness.PROFILE)
@Import(AccountJwtSignerLifecycleComponents.class)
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
  AccountInstalledFixtureReadiness accountInstalledFixtureReadiness(
      AccountInstalledFixtureScope scope,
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
      @Value("${FIREMUD_GRPC_CERT_CHAIN_PATH:}") String certificate,
      @Value("${FIREMUD_GRPC_PRIVATE_KEY_PATH:}") String privateKey,
      @Value("${FIREMUD_GRPC_CA_CERT_PATH:}") String ca)
      throws IOException, GeneralSecurityException {
    return new AccountInstalledFixtureReadiness(
        scope,
        probes,
        repository,
        inventory,
        jwks,
        materializer,
        readiness,
        new TransactionTemplate(transactions),
        new LocalPod(namespace, podUid, podIp, port),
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
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      AccountJwtReadinessProbeService probes,
      AccountJwtValidatorInventorySource inventory,
      AccountJwtJwksTrustedSource jwks,
      AccountJwtSignerMaterializerTrustBinding materializer,
      AccountJwtJwksApiBinding api) {
    return AccountFixtureGameSessionReadinessClient.explicitOwnerRegistration(
        namespace, probes, inventory, jwks, materializer, api);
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
      AccountInstalledFixtureReadiness fixture) {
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
          if (!headers.containsKey(AUTHORIZATION)
              && call.getAttributes().get(Grpc.TRANSPORT_ATTR_LOCAL_ADDR)
                  instanceof InetSocketAddress listener) {
            var tls = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (tls != null) {
              var peer = AccountJwtReadinessTrustBinding.identifyPeer(tls.getPeerCertificates());
              try {
                fixture.requireReceiverPeer(service, listener.getPort(), peer);
              } catch (InventoryUnavailableException unavailable) {
                call.close(
                    Status.UNAVAILABLE.withDescription("Fixture validator inventory unavailable"),
                    new Metadata());
                return new ServerCall.Listener<>() {};
              } catch (RuntimeException failure) {
                if (AccountInstalledFixtureReadiness.isStorageUnavailable(failure)) {
                  call.close(
                      Status.UNAVAILABLE.withDescription("Fixture owner storage unavailable"),
                      new Metadata());
                  return new ServerCall.Listener<>() {};
                }
                throw failure;
              }
              return next.startCall(call, headers);
            }
          }
        } catch (IOException | RuntimeException refused) {
          // The listener, TLS peer and installed validator inventory must all be current.
        }
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
    };
  }
}
