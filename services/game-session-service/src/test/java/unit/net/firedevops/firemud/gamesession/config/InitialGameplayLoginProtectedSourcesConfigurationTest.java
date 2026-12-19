package net.firedevops.firemud.gamesession.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import net.firedevops.firemud.common.config.InstalledPlayCoordinationTls;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.gamesession.repository.PinnedRedisClient;
import net.firedevops.firemud.gamesession.service.GameSessionJwtReadinessProbeOwnerClient;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCoordinationQualification;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisBinding;
import net.firedevops.firemud.gamesession.service.LettuceInitialGameplayLoginConnectionProvider;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

/** Dedicated Redis composition proof with a controlled client; no live source is contacted. */
class InitialGameplayLoginProtectedSourcesConfigurationTest {
  private static final String PREFIX =
      "firemud.game-session.initial-gameplay-login.protected-sources.";
  private static final String COORDINATION_URI =
      "rediss://gamesession_coord_app:test-only-password@coordination.example.invalid:6380/0";
  private final InitialGameplayLoginProtectedSourcesConfiguration configuration =
      new InitialGameplayLoginProtectedSourcesConfiguration();

  @Test
  void installedCoordinationTrustUsesPinnedCaOnlyInTheHeldKindScope() throws Exception {
    var ca = LoopbackMtlsTestPki.createInProcess("Coordination Test CA").caCertificate();
    String derBase64 = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(ca.getEncoded());
    byte[] pem =
        ("-----BEGIN CERTIFICATE-----\n" + derBase64 + "\n-----END CERTIFICATE-----\n")
            .getBytes(StandardCharsets.US_ASCII);
    var environment = new MockEnvironment().withProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE", "dev");
    environment.setActiveProfiles("installed-play-kind");
    String configuredUri = "rediss://gamesession_coord_app:password@redis-coord:6379/0";
    var uri =
        InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            configuredUri, 500);
    String encoded = Base64.getEncoder().encodeToString(pem);
    String pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pem));
    var options = InstalledPlayCoordinationTls.options(uri, environment, encoded, pin);
    assertThat(options.orElseThrow().createSslContextBuilder().build()).isNotNull();
    assertThat(uri.isVerifyPeer()).isTrue();

    String wrongPin = (pin.startsWith("0") ? "1" : "0") + pin.substring(1);
    var waivers = new DefaultListableBeanFactory().getBeanProvider(PreV1GateWaivers.class);
    var client = mock(PinnedRedisClient.class);
    try (var factory = mockStatic(PinnedRedisClient.class)) {
      factory
          .when(() -> PinnedRedisClient.create(any(RedisURI.class), any(SslOptions.class)))
          .thenReturn(client);

      assertThatThrownBy(() ->
              configuration.initialGameplayLoginCoordinationConnections(
                  configuredUri, 500, encoded, wrongPin, environment, waivers))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Protected Game Session initial LOGIN sources required")
          .hasNoCause();
      environment.setActiveProfiles("dev");
      assertThatThrownBy(() ->
              configuration.initialGameplayLoginCoordinationConnections(
                  configuredUri, 500, encoded, pin, environment, waivers))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Protected Game Session initial LOGIN sources required")
          .hasNoCause();
      factory.verifyNoInteractions();

      environment.setActiveProfiles("installed-play-kind");
      try (var provider =
          configuration.initialGameplayLoginCoordinationConnections(
              configuredUri, 500, encoded, pin, environment, waivers)) {
        assertThat(provider).isNotNull();
        var deliveredUri = ArgumentCaptor.forClass(RedisURI.class);
        var deliveredOptions = ArgumentCaptor.forClass(SslOptions.class);
        factory.verify(
            () -> PinnedRedisClient.create(deliveredUri.capture(), deliveredOptions.capture()));
        assertThat(deliveredUri.getValue().getHost()).isEqualTo("redis-coord");
        assertThat(deliveredUri.getValue().getPort()).isEqualTo(6379);
        assertThat(deliveredUri.getValue().isVerifyPeer()).isTrue();
        assertThat(deliveredOptions.getValue().createSslContextBuilder().build()).isNotNull();
        factory.verifyNoMoreInteractions();
      }
    }
    verify(client).shutdown();

    environment.setProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE", "other");
    assertThatThrownBy(() -> InstalledPlayCoordinationTls.options(uri, environment, encoded, pin))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
    assertThatThrownBy(() -> InstalledPlayCoordinationTls.options(uri, environment, "", ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Installed PLAY Coordination CA trust is invalid")
        .hasNoCause();
  }

  @Test
  void absentInstalledCoordinationTrustIsOnlyOptionalForOrdinaryProfiles() {
    var uri = mock(RedisURI.class);
    var environment = new MockEnvironment();
    environment.setActiveProfiles("dev");
    assertThat(InstalledPlayCoordinationTls.options(uri, environment, "", "")).isEmpty();

    for (String profile : new String[] {"installed-play-kind", "installed-play-first-open-only"}) {
      environment.setActiveProfiles(profile);
      assertThatThrownBy(() -> InstalledPlayCoordinationTls.options(uri, environment, "", ""))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Installed PLAY Coordination CA trust is invalid")
          .hasNoCause();
    }
  }

  @Test
  void sourcesAreDisabledByDefaultAndWhenExplicitlyDisabled() {
    for (String enabled : new String[] {"", PREFIX + "enabled=false"}) {
      var runner =
          new ApplicationContextRunner()
              .withUserConfiguration(InitialGameplayLoginProtectedSourcesConfiguration.class);
      if (!enabled.isEmpty()) runner = runner.withPropertyValues(enabled);
      runner.run(context -> {
        assertThat(context).hasNotFailed();
        assertThat(context).doesNotHaveBean(AccountAsymmetricJwtVerifier.class);
        assertThat(context).doesNotHaveBean(InitialGameplayLoginRedisBinding.class);
        assertThat(context).doesNotHaveBean(LettuceInitialGameplayLoginConnectionProvider.class);
      });
    }
  }

  @Test
  void enablingWithoutDeliveredCoordinationInputsFailsComposition() {
    new ApplicationContextRunner()
        .withUserConfiguration(InitialGameplayLoginProtectedSourcesConfiguration.class)
        .withPropertyValues(PREFIX + "enabled=true")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void plaintextCoordinationIsAcceptedOnlyUnderPreV1Waiver() {
    String plaintext = COORDINATION_URI.replaceFirst("^rediss:", "redis:");
    assertThatThrownBy(() ->
            InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
                plaintext, 875))
        .isInstanceOf(IllegalArgumentException.class);

    RedisURI waived =
        InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            plaintext, 875, true);

    assertThat(waived.isSsl()).isFalse();
    assertThat(waived.getDatabase()).isZero();
  }

  @Test
  void preV1QualificationLeaseExistsOnlyUnderWaiver() throws Exception {
    var configuration = new InitialGameplayLoginProtectedSourcesConfiguration();
    assertThatThrownBy(() ->
            configuration.preV1InitialGameplayLoginQualification(
                net.firedevops.firemud.common.prev1.PreV1GateWaivers.disabled()))
        .isInstanceOf(IllegalStateException.class);

    var qualification =
        configuration.preV1InitialGameplayLoginQualification(
            net.firedevops.firemud.common.prev1.PreV1GateWaivers.enabledForTest());
    try (var first = qualification.acquire("scope", "binding").orElseThrow();
        var second = qualification.acquire("scope", "binding").orElseThrow()) {
      assertThat(first.protectedBindingId()).isEqualTo("binding");
      assertThat(second.fence()).isGreaterThan(first.fence()).isPositive();
    }
  }

  @Test
  void dedicatedUriRequiresExactTlsPrincipalDatabaseAndFiniteDeadline() {
    RedisURI uri =
        InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            COORDINATION_URI, 875);

    assertThat(uri.getHost()).isEqualTo("coordination.example.invalid");
    assertThat(uri.getPort()).isEqualTo(6380);
    assertThat(uri.isSsl()).isTrue();
    assertThat(uri.isVerifyPeer()).isTrue();
    assertThat(uri.getDatabase()).isZero();
    assertThat(uri.getTimeout()).isEqualTo(Duration.ofMillis(875));
    var credentials =
        uri.getCredentialsProvider().resolveCredentials().block(Duration.ofSeconds(1));
    assertThat(credentials).isNotNull();
    assertThat(credentials.getUsername()).isEqualTo(InitialGameplayLoginRedisBinding.PRINCIPAL);
    assertThat(credentials.getPassword()).containsExactly("test-only-password".toCharArray());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "redis://gamesession_coord_app:secret@coordination.example.invalid:6380/0",
        "rediss://default:secret@coordination.example.invalid:6380/0",
        "rediss://account_coord_app:secret@coordination.example.invalid:6380/0",
        "rediss://gamesession_coord_app:@coordination.example.invalid:6380/0",
        "rediss://gamesession_coord_app:secret@coordination.example.invalid/0",
        "rediss://gamesession_coord_app:secret@coordination.example.invalid:6380",
        "rediss://gamesession_coord_app:secret@coordination.example.invalid:6380/1",
        "rediss://gamesession_coord_app:secret@coordination.example.invalid:6380/0?verifyPeer=false",
        "rediss://gamesession_coord_app:secret@coordination.example.invalid:6380/0#alternate",
        "rediss://gamesession_coord_app:secret@coordination.example.invalid:99999/0",
        "rediss://gamesession_coord_app:secret@coordination.example.invalid:6380/0 bad"
      })
  void rejectsAmbientPlaintextChangedOrAmbiguousCoordinationSources(String uri) {
    assertThatThrownBy(() ->
            InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(uri, 875))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Protected Game Session initial LOGIN sources required")
        .hasNoCause();
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 60_001})
  void rejectsUnboundedCommandDeadlines(int timeoutMillis) {
    assertThatThrownBy(() ->
            InitialGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
                COORDINATION_URI, timeoutMillis))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
  }

  @Test
  void sourceBindingRequiresExplicitProfileIdentityAndAcknowledgements() {
    var connections = mock(LettuceInitialGameplayLoginConnectionProvider.class);
    assertThatThrownBy(() ->
            configuration.initialGameplayLoginRedisBinding(
                connections, "", "REPLICATED", 1, 1, 875))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Protected Coordination binding identity required")
        .hasNoCause();
    assertThatThrownBy(() ->
            configuration.initialGameplayLoginRedisBinding(
                connections, "delivered-binding", "", 1, 1, 875))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Protected Coordination profile is invalid")
        .hasNoCause();
    assertThatThrownBy(() ->
            configuration.initialGameplayLoginRedisBinding(
                connections, "delivered-binding", "REPLICATED", 1, 0, 875))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Explicit Coordination ACK policy is invalid")
        .hasNoCause();
    assertThatThrownBy(() ->
            configuration.initialGameplayLoginRedisBinding(
                connections, "delivered-binding", "SINGLE_NODE_NO_FAILOVER", 1, 1, 875))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Explicit Coordination ACK policy is invalid")
        .hasNoCause();
    verifyNoInteractions(connections);
  }

  @Test
  void invalidBindingDiagnosticsDoNotRetainDeliveredValuesOrCauses() {
    var connections = mock(LettuceInitialGameplayLoginConnectionProvider.class);
    assertThatThrownBy(() ->
            configuration.initialGameplayLoginRedisBinding(
                connections,
                "delivered-binding",
                "rediss://user:do-not-log@private.example.invalid:6380/0",
                1,
                1,
                875))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Protected Coordination profile is invalid")
        .hasNoCause();
    assertThatThrownBy(() ->
            configuration.initialGameplayLoginRedisBinding(
                connections, "do-not-log-binding\n", "REPLICATED", 1, 1, 875))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Protected Coordination binding identity required")
        .hasNoCause();
    verifyNoInteractions(connections);
  }

  @Test
  void concreteRedisSourceDoesNotSupplyVerifierMaintenanceAuthorityOrLogin() {
    var client = mock(PinnedRedisClient.class);
    try (var factory = mockStatic(PinnedRedisClient.class)) {
      factory.when(() -> PinnedRedisClient.create(any(RedisURI.class))).thenReturn(client);
      new ApplicationContextRunner()
          .withUserConfiguration(
              InitialGameplayLoginProtectedSourcesConfiguration.class,
              AuthenticatedGameplayRuntimeConfiguration.class)
          .withPropertyValues(completeProperties())
          .run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(GameSessionJwtReadinessProbeOwnerClient.class);
            assertThat(context).doesNotHaveBean(AccountPublicJwksCache.class);
            assertThat(context).doesNotHaveBean(AccountAsymmetricJwtVerifier.class);
            assertThat(context).hasSingleBean(InitialGameplayLoginRedisBinding.class);
            assertThat(context)
                .doesNotHaveBean(InitialGameplayLoginCoordinationQualification.class);
            assertThat(context).doesNotHaveBean(InitialGameplayLoginOwner.class);
            var binding = context.getBean(InitialGameplayLoginRedisBinding.class);
            assertThat(binding.protectedBindingId()).isEqualTo("delivered-binding");
            assertThat(binding.acknowledgementPolicy().requiredReplicaAofCount()).isEqualTo(1);
          });
      verify(client, times(1)).shutdown();
    }
  }

  private static String[] completeProperties() {
    return new String[] {
      PREFIX + "enabled=true",
      PREFIX + "coordination.uri=" + COORDINATION_URI,
      PREFIX + "coordination.command-timeout-millis=875",
      PREFIX + "coordination.protected-binding-id=delivered-binding",
      PREFIX + "coordination.profile=REPLICATED",
      PREFIX + "coordination.required-local-aof-count=1",
      PREFIX + "coordination.required-replica-aof-count=1",
      PREFIX + "coordination.acknowledgement-timeout-millis=875"
    };
  }
}
