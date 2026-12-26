package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.nio.file.Files;
import java.nio.file.Path;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class AccountFirstWalkCreatorTermsTest {
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private FirstWalkWorkload workload;

  @BeforeEach
  void install() throws Exception {
    install = AccountFirstWalkTestInstall.create(directory);
    var environment = new MockEnvironment();
    for (var property : install.properties())
      environment.withProperty(name(property), value(property));
    workload =
        FirstWalkWorkload.require(
            environment,
            "account-service",
            install.tls(),
            new LoggingInterceptor(mock(RuntimeIdentity.class)),
            new MetricsInterceptor(new SimpleMeterRegistry()),
            new TracingInterceptor(OpenTelemetry.noop().getTracer("test")));
  }

  @Test
  void readsTheInstallersOwnWordsAndRefusesAnythingElse() throws Exception {
    var terms = AccountFirstWalkCreatorTerms.terms(workload);
    assertThat(new String(terms.document(), java.nio.charset.StandardCharsets.UTF_8))
        .isEqualTo("Test-only terms.");
    assertThat(terms.adultStatement()).isEqualTo("Test statement");

    var valid = Files.readString(install.root().resolve("creator-terms/terms.json"));
    for (var changed :
        new String[] {
          valid.replace("\"adultStatement\":\"Test statement\",", ""),
          valid.replace("{\"schema\"", "{\"extra\":1,\"schema\""),
          valid.replace("\"operatorIdentityVersion\":1", "\"operatorIdentityVersion\":0"),
          valid.replace("2026-01-01T00:00:00Z", "tomorrow"),
          valid.replace(
              "99999999-9999-4999-8999-999999999999", "88888888-8888-4888-8888-888888888888"),
          valid + "{}"
        }) {
      install.write("creator-terms/terms.json", changed);
      assertThatThrownBy(() -> AccountFirstWalkCreatorTerms.terms(workload))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageNotContaining("Test statement");
    }
  }

  @Test
  void refusesAnEnvironmentFileFromAnotherCluster() {
    var api = mock(AccountJwtJwksApiBinding.class);
    var actual = mock(AccountJwtJwksApiBinding.ParsedBinding.class);
    when(api.current()).thenReturn(actual);
    when(actual.expectedNamespaceUid()).thenReturn(FirstWalkTestInstall.NAMESPACE_UID);
    when(actual.expectedClusterIncarnationUid()).thenReturn(FirstWalkTestInstall.CLUSTER_UID);
    assertThat(
            AccountFirstWalkCreatorTerms.environment(workload, api)
                .currentBoundary()
                .environmentBoundary())
        .startsWith("playable-dev/");
    when(actual.expectedClusterIncarnationUid()).thenReturn("12121212-1212-4121-8121-121212121212");
    assertThatThrownBy(() -> AccountFirstWalkCreatorTerms.environment(workload, api))
        .hasMessageContaining("another installation");
  }

  private static String name(String property) {
    return property.substring(0, property.indexOf('='));
  }

  private static String value(String property) {
    return property.substring(property.indexOf('=') + 1);
  }
}
