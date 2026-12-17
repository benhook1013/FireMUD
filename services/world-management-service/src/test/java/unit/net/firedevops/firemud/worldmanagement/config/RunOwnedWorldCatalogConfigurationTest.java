package net.firedevops.firemud.worldmanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.BindableService;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import java.util.List;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.worldmanagement.v1.PingRequest;
import net.firedevops.firemud.worldmanagement.v1.PingResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldRuntimeFamilyCatalogReadServiceGrpc;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.transaction.PlatformTransactionManager;

class RunOwnedWorldCatalogConfigurationTest {
  private static final String PROFILE = "run-owned-kind-runtime-catalog";
  private static final String FIXTURE = "firemud.smoke.kind-runtime-catalog.enabled=true";
  private static final String NAMESPACE = "firemud.grpc.workload-namespace=";

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(RunOwnedWorldCatalogConfiguration.class)
          .withConfiguration(AutoConfigurations.of(CommonSecurityAutoConfiguration.class))
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withBean("jwtUtil", JwtUtil.class, () -> mock(JwtUtil.class))
          .withBean(
              GrpcAuthProperties.class,
              () -> {
                var auth = new GrpcAuthProperties();
                auth.setPublicMethods(
                    List.of(WorldManagementServiceGrpc.getPingMethod().getFullMethodName()));
                return auth;
              });

  @Test
  void catalogRegistersOnlyWithTheExplicitFixtureProfileAndEnabledAuthentication() {
    contextRunner
        .withPropertyValues(FIXTURE)
        .run(context -> absent(context.getBeansOfType(BindableService.class)));
    contextRunner
        .withPropertyValues("spring.profiles.active=" + PROFILE)
        .run(context -> absent(context.getBeansOfType(BindableService.class)));
    contextRunner
        .withPropertyValues(FIXTURE, "spring.profiles.active=prod," + PROFILE, NAMESPACE + "dev")
        .run(context -> absent(context.getBeansOfType(BindableService.class)));
    contextRunner
        .withPropertyValues(
            FIXTURE,
            "spring.profiles.active=" + PROFILE,
            NAMESPACE + "dev",
            "firemud.auth.grpc.interceptor-enabled=false")
        .run(context -> absent(context.getBeansOfType(BindableService.class)));
  }

  @Test
  void fixtureRegistersExactlyTheCatalogReceiverAndItsAuthentication() {
    contextRunner
        .withPropertyValues(FIXTURE, "spring.profiles.active=" + PROFILE, NAMESPACE + "dev")
        .run(context -> {
          assertThat(context).hasSingleBean(BindableService.class);
          assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
          assertThat(context.getBeansWithAnnotation(GlobalServerInterceptor.class).values())
              .containsExactly(context.getBean(RunOwnedRuntimeCatalogTransport.class));
          var endpoint = context.getBean(BindableService.class).bindService();
          assertThat(endpoint.getServiceDescriptor().getName())
              .isEqualTo(WorldRuntimeFamilyCatalogReadServiceGrpc.SERVICE_NAME);
        });
  }

  @Test
  @SuppressWarnings("unchecked") // Mockito cannot receive a parameterized class literal.
  void fixtureAuthenticatorForwardsConfiguredPublicWorldPingWithoutToken() {
    contextRunner
        .withPropertyValues(FIXTURE, "spring.profiles.active=" + PROFILE, NAMESPACE + "dev")
        .run(context -> {
          var interceptor = context.getBean(RunOwnedRuntimeCatalogTransport.class);
          assertThat(context.getBeansWithAnnotation(GlobalServerInterceptor.class).values())
              .containsExactly(interceptor);
          ServerCall<PingRequest, PingResponse> call = mock(ServerCall.class);
          when(call.getMethodDescriptor()).thenReturn(WorldManagementServiceGrpc.getPingMethod());
          var headers = new Metadata();
          ServerCall.Listener<PingRequest> listener = mock(ServerCall.Listener.class);
          var returned =
              interceptor.interceptCall(
                  call,
                  headers,
                  (forwardedCall, forwardedHeaders) -> {
                    assertThat(forwardedCall.getMethodDescriptor())
                        .isSameAs(WorldManagementServiceGrpc.getPingMethod());
                    assertThat(forwardedHeaders).isSameAs(headers);
                    return listener;
                  });
          returned.onHalfClose();
          verify(listener).onHalfClose();
        });
  }

  @Test
  void ordinaryWorldUsesOnlyTheSharedAuthenticator() {
    contextRunner.run(context -> {
      assertThat(context).doesNotHaveBean(BindableService.class);
      assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
      assertThat(context.getBeansWithAnnotation(GlobalServerInterceptor.class).values())
          .containsExactly(context.getBean(AuthTokenInterceptor.class));
    });
  }

  @Test
  void misboundFixtureRefusesToStart() {
    contextRunner
        .withPropertyValues(FIXTURE, "spring.profiles.active=" + PROFILE, NAMESPACE + "other")
        .run(context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Run-owned catalog transport requires the dev namespace"));
  }

  private static void absent(java.util.Map<String, BindableService> endpoints) {
    assertThat(endpoints).isEmpty();
  }
}
