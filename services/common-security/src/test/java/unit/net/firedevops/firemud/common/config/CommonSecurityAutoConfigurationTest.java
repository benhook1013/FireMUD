package unit.net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.Empty;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import io.grpc.stub.AbstractStub;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.security.SignatureException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.config.CommonSecurityServletAutoConfiguration;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.common.security.HttpAuthProperties;
import net.firedevops.firemud.common.security.HttpJwtAuthInterceptor;
import net.firedevops.firemud.common.security.JwtAuthProperties;
import net.firedevops.firemud.common.security.JwtUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

class CommonSecurityAutoConfigurationTest {
  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  ConfigurationPropertiesAutoConfiguration.class,
                  CommonSecurityAutoConfiguration.class,
                  CommonSecurityServletAutoConfiguration.class));

  @Test
  void registersSharedGrpcAuthInterceptorWhenEnabled() {
    contextRunner
        .withPropertyValues(
            "firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234",
            "firemud.auth.grpc.public-methods[0]=firemud.gateway.v1.GatewayManagementService/Ping")
        .run(ctx -> {
          assertThat(ctx).hasSingleBean(AuthTokenInterceptor.class);
          GrpcAuthProperties props = ctx.getBean(GrpcAuthProperties.class);
          assertThat(props.getPublicMethods())
              .containsExactly("firemud.gateway.v1.GatewayManagementService/Ping");
        });
  }

  @Test
  void registersSharedHttpAuthWhenEnabled() {
    new WebApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ConfigurationPropertiesAutoConfiguration.class,
                CommonSecurityAutoConfiguration.class,
                CommonSecurityServletAutoConfiguration.class))
        .withPropertyValues(
            "firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234",
            "firemud.auth.http.enabled=true",
            "firemud.auth.http.public-routes[0].method=GET",
            "firemud.auth.http.public-routes[0].path-pattern=/ping")
        .run(ctx -> {
          assertThat(ctx).hasSingleBean(HttpJwtAuthInterceptor.class);
          HttpAuthProperties props = ctx.getBean(HttpAuthProperties.class);
          assertThat(props.getPublicRoutes()).hasSize(1);
          assertThat(props.getPublicRoutes().get(0).getMethod()).isEqualTo("GET");
          assertThat(props.getPublicRoutes().get(0).getPathPattern()).isEqualTo("/ping");
        });
  }

  @Test
  void reactiveAppsDoNotLoadServletHttpAuthAutoConfiguration() {
    new ReactiveWebApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ConfigurationPropertiesAutoConfiguration.class,
                CommonSecurityAutoConfiguration.class,
                CommonSecurityServletAutoConfiguration.class))
        .withPropertyValues(
            "firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234",
            "firemud.auth.http.enabled=true")
        .run(ctx -> {
          assertThat(ctx).doesNotHaveBean(HttpJwtAuthInterceptor.class);
          assertThat(ctx).hasSingleBean(JwtUtil.class);
        });
  }

  @Test
  void sharedGrpcAuthInterceptorCanBeDisabledForCustomServerPolicy() {
    contextRunner
        .withPropertyValues(
            "firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234",
            "firemud.auth.grpc.interceptor-enabled=false")
        .run(ctx -> {
          assertThat(ctx).doesNotHaveBean(AuthTokenInterceptor.class);
          assertThat(ctx).hasSingleBean(JwtUtil.class);
        });
  }

  @Test
  void configuredPublicMethodsBypassBearerRequirement() {
    contextRunner
        .withPropertyValues(
            "firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234",
            "firemud.auth.grpc.public-methods[0]=demo.Service/Ping")
        .run(ctx -> {
          AuthTokenInterceptor interceptor = ctx.getBean(AuthTokenInterceptor.class);
          @SuppressWarnings({"rawtypes", "unchecked"})
          ServerCall call = Mockito.mock(ServerCall.class);
          @SuppressWarnings({"rawtypes", "unchecked"})
          ServerCallHandler next = Mockito.mock(ServerCallHandler.class);
          MethodDescriptor<Empty, Empty> methodDescriptor = unaryMethod("demo.Service/Ping");
          Mockito.when(call.getMethodDescriptor()).thenReturn(methodDescriptor);
          Mockito.when(next.startCall(Mockito.any(ServerCall.class), Mockito.any(Metadata.class)))
              .thenReturn(new ServerCall.Listener<>() {});

          interceptor.interceptCall(call, new Metadata(), next);

          ArgumentCaptor<ServerCall> forwardedCallCaptor =
              ArgumentCaptor.forClass(ServerCall.class);
          Mockito.verify(next)
              .startCall(forwardedCallCaptor.capture(), Mockito.any(Metadata.class));
          ServerCall forwardedCall = forwardedCallCaptor.getValue();
          assertThat(forwardedCall).isNotSameAs(call);
          assertThat(forwardedCall.getMethodDescriptor()).isSameAs(methodDescriptor);

          forwardedCall.close(Status.OK, new Metadata());
          Mockito.verify(call).close(Mockito.eq(Status.OK), Mockito.any(Metadata.class));
        });
  }

  @Test
  void jwtUtilStillCarriesRoleClaims() {
    contextRunner
        .withPropertyValues("firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234")
        .run(ctx -> {
          JwtUtil jwtUtil = ctx.getBean(JwtUtil.class);
          String token =
              jwtUtil.generateToken(
                  "user", java.util.Map.of("globalRoles", List.of("platformAdmin")));
          Jws<Claims> claims = jwtUtil.parseToken(token);
          assertThat(claims.getPayload().getSubject()).isEqualTo("user");
          assertThat(claims.getPayload().get("globalRoles", List.class))
              .containsExactly("platformAdmin");
        });
  }

  @Test
  void jwtUtilCanInitializeFromSecretPathWithoutInlineSecret() throws Exception {
    Path secretFile = Files.createTempFile("firemud-jwt-secret", ".txt");
    Files.writeString(secretFile, "testsecretkeytestsecretkeytest1234");

    contextRunner
        .withPropertyValues("firemud.auth.jwt-secret-path=" + secretFile)
        .run(ctx -> {
          assertThat(ctx).hasSingleBean(JwtUtil.class);
          JwtUtil jwtUtil = ctx.getBean(JwtUtil.class);
          String token = jwtUtil.generateToken("user", java.util.Map.of());
          Jws<Claims> claims = jwtUtil.parseToken(token);
          assertThat(claims.getPayload().getSubject()).isEqualTo("user");
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "installed-play-kind,run-owned-kind-runtime-catalog",
        "installed-play-kind,run-owned-kind-runtime-catalog,installed-play-first-open-only"
      })
  void installedGameSessionStartsWithoutASharedJwtSecret(String profiles) {
    kindReceiverContext()
        .withPropertyValues(
            "spring.application.name=game-session-service", "spring.profiles.active=" + profiles)
        .run(gameSession -> {
          assertThat(gameSession).hasSingleBean(JwtUtil.class);
          assertThat(gameSession.getBean(JwtAuthProperties.class).getJwtSecret()).isNull();
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "installed-play-kind,run-owned-kind-runtime-catalog",
        "installed-play-kind,run-owned-kind-runtime-catalog,installed-play-first-open-only"
      })
  void kindReceiversUseDistinctInMemoryLegacyKeys(String profiles) {
    kindReceiverContext()
        .withPropertyValues("spring.profiles.active=installed-play-kind,local-fixture")
        .run(account -> {
          assertThat(account).hasSingleBean(JwtUtil.class);
          assertThat(account.getBean(JwtAuthProperties.class).getJwtSecret()).isNull();
          JwtUtil accountJwt = account.getBean(JwtUtil.class);
          String token = accountJwt.generateToken("demo", Map.of());
          assertThat(accountJwt.parseToken(token).getPayload().getSubject()).isEqualTo("demo");

          var gameSessionContexts =
              kindReceiverContext()
                  .withPropertyValues(
                      "spring.application.name=game-session-service",
                      "spring.profiles.active=" + profiles);
          gameSessionContexts.run(gameSession -> {
            assertThat(gameSession).hasSingleBean(JwtUtil.class);
            JwtUtil issuer = gameSession.getBean(JwtUtil.class);
            assertThatThrownBy(() -> issuer.parseToken(token))
                .isInstanceOf(SignatureException.class);
            String syntheticGameSessionToken = issuer.generateToken("fixture-subject", Map.of());
            assertThat(issuer.parseToken(syntheticGameSessionToken).getPayload().getSubject())
                .isEqualTo("fixture-subject");

            gameSessionContexts.run(second -> {
              assertThat(second).hasSingleBean(JwtUtil.class);
              assertThatThrownBy(
                      () -> second.getBean(JwtUtil.class).parseToken(syntheticGameSessionToken))
                  .isInstanceOf(SignatureException.class);
            });
          });
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED=false",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=false",
        "FIREMUD_GRPC_WORKLOAD_NAMESPACE=production",
        "FIREMUD_JWT_VERIFIER_CONFIG=",
        "spring.application.name=world-management-service",
        "spring.profiles.active=installed-play-kind,prod",
        "spring.profiles.active=installed-play-kind,installed-play-first-open-only",
        "spring.profiles.active=dev"
      })
  void kindReceiverLegacyKeyRequiresEveryFixtureCondition(String overridingProperty) {
    kindReceiverContext()
        .withPropertyValues(overridingProperty)
        .run(ctx -> {
          assertThat(ctx).hasFailed();
          assertThat(ctx.getStartupFailure())
              .hasRootCauseMessage(
                  "firemud.auth.jwt-secret or firemud.auth.jwt-secret-path must be set");
        });
  }

  @Test
  void installedSignerFixtureRejectsAnInjectedSharedJwtSecret() {
    kindReceiverContext()
        .withPropertyValues("firemud.auth.jwt-secret=must-not-be-used-by-installed-signer-fixture")
        .run(ctx -> {
          assertThat(ctx).hasFailed();
          assertThat(ctx.getStartupFailure())
              .hasRootCauseMessage("Installed signer fixture does not accept a shared JWT secret");
        });
  }

  @Test
  void processLocalKeyIsDifferentInEveryProcess() {
    var local = contextRunner.withPropertyValues("firemud.auth.jwt-process-local=true");
    local.run(first -> {
      String token = first.getBean(JwtUtil.class).generateToken("subject", Map.of());
      assertThat(first.getBean(JwtUtil.class).parseToken(token)).isNotNull();
      local.run(second ->
          assertThatThrownBy(() -> second.getBean(JwtUtil.class).parseToken(token))
              .isInstanceOf(SignatureException.class));
    });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "firemud.auth.jwt-secret=a-shared-secret-of-sufficient-length",
        "firemud.auth.jwt-secret-path=/run/shared"
      })
  void processLocalKeyRefusesASharedSecret(String shared) {
    contextRunner
        .withPropertyValues("firemud.auth.jwt-process-local=true", shared)
        .run(ctx ->
            assertThat(ctx.getStartupFailure())
                .hasRootCauseMessage(
                    "firemud.auth.jwt-process-local does not accept a shared JWT secret"));
  }

  private ApplicationContextRunner kindReceiverContext() {
    return contextRunner.withPropertyValues(
        "spring.application.name=account-service",
        "spring.profiles.active=installed-play-kind",
        "FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED=true",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true",
        "FIREMUD_GRPC_WORKLOAD_NAMESPACE=dev",
        "FIREMUD_JWT_VERIFIER_CONFIG={}");
  }

  @Test
  void protectedMethodsStillRequireBearerToken() {
    contextRunner
        .withPropertyValues("firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234")
        .run(ctx -> {
          AuthTokenInterceptor interceptor = ctx.getBean(AuthTokenInterceptor.class);
          @SuppressWarnings({"rawtypes", "unchecked"})
          ServerCall call = Mockito.mock(ServerCall.class);
          @SuppressWarnings({"rawtypes", "unchecked"})
          ServerCallHandler next = Mockito.mock(ServerCallHandler.class);
          MethodDescriptor<Empty, Empty> methodDescriptor = unaryMethod("demo.Service/Protected");
          Mockito.when(call.getMethodDescriptor()).thenReturn(methodDescriptor);

          interceptor.interceptCall(call, new Metadata(), next);

          ArgumentCaptor<Status> statusCaptor = ArgumentCaptor.forClass(Status.class);
          Mockito.verify(call).close(statusCaptor.capture(), Mockito.any(Metadata.class));
          assertThat(statusCaptor.getValue().getCode()).isEqualTo(Status.UNAUTHENTICATED.getCode());
        });
  }

  @Test
  void outboundStubCustomizerCanForceInternalServiceIdentity() {
    contextRunner
        .withBean(
            RuntimeIdentity.class,
            () ->
                new RuntimeIdentity(
                    "game-logic-service",
                    "gl-1",
                    "localhost",
                    java.time.Instant.now(),
                    "1.0.0",
                    "abc123",
                    "local"))
        .withPropertyValues(
            "firemud.auth.jwt-secret=testsecretkeytestsecretkeytest1234",
            "firemud.auth.grpc.force-internal-service-outbound=true")
        .run(ctx -> {
          BlockingGrpcStubCustomizer customizer = ctx.getBean(BlockingGrpcStubCustomizer.class);
          CapturingStub stub = new CapturingStub();

          assertThat(customizer.customize(stub)).isNotSameAs(stub);
        });
  }

  private MethodDescriptor<Empty, Empty> unaryMethod(String fullMethodName) {
    return MethodDescriptor.<Empty, Empty>newBuilder()
        .setFullMethodName(fullMethodName)
        .setType(MethodDescriptor.MethodType.UNARY)
        .setRequestMarshaller(io.grpc.protobuf.ProtoUtils.marshaller(Empty.getDefaultInstance()))
        .setResponseMarshaller(io.grpc.protobuf.ProtoUtils.marshaller(Empty.getDefaultInstance()))
        .build();
  }

  private static final class CapturingStub extends AbstractStub<CapturingStub> {
    private CapturingStub() {
      super(Mockito.mock(io.grpc.Channel.class), io.grpc.CallOptions.DEFAULT);
    }

    private CapturingStub(io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      super(channel, callOptions);
    }

    @Override
    protected CapturingStub build(io.grpc.Channel channel, io.grpc.CallOptions callOptions) {
      return new CapturingStub(channel, callOptions);
    }
  }
}
