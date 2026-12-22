package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.CommonGrpcRequestBoundsAutoConfiguration;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcServerConfiguration;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.config.CanonicalGameplayAdmissionDecisionReadConfiguration;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayAdmissionDecisionReadServiceGrpc;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration;
import org.springframework.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;
import org.springframework.grpc.server.GrpcServerFactory;

class CanonicalGameplayAdmissionDiscoveryRegistrationMtlsIntegrationTest {
  private static final String NAMESPACE = "test";
  private static final String SERVER = "game-session";
  private static final String ACCOUNT = "account";
  private static final String TEST_KEY_PASSWORD = "fixture-only";

  @Test
  void configuredListenerReturnsCompleteDiscoveryToAccountWorkload(@TempDir Path temp)
      throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "Game Session discovery test",
            new IdentitySpec(SERVER, "spiffe://firemud/ns/test/sa/game-session-service", true),
            new IdentitySpec(ACCOUNT, "spiffe://firemud/ns/test/sa/account-service", false));
    var bundles = serverBundles(pki);
    var serverClientTls = pki.clientProperties(temp, pki.identity(SERVER));
    var accountTls = pki.clientProperties(temp, pki.identity(ACCOUNT));
    var routes = mock(CanonicalPlayerRouteReadService.class);
    when(routes.readVisiblePublicProductionTargets()).thenReturn(List.of());
    var yaml =
        new YamlPropertySourceLoader()
            .load("game-session", new FileSystemResource("src/main/resources/application.yml"));
    int port = loopbackPort();
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService("127.0.0.1:" + port);
    var selector =
        new CanonicalGameplayAdmissionDecisionReadGrpcCodec.DiscoveryRequest(
            UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"), NAMESPACE);

    new ApplicationContextRunner()
        .withInitializer(context ->
            yaml.forEach(source -> context.getEnvironment().getPropertySources().addLast(source)))
        .withConfiguration(
            AutoConfigurations.of(
                ConfigurationPropertiesAutoConfiguration.class,
                CommonSecurityAutoConfiguration.class,
                CommonGrpcRequestBoundsAutoConfiguration.class,
                GrpcServerFactoryAutoConfiguration.class,
                GrpcServerAutoConfiguration.class))
        .withUserConfiguration(
            CommonGrpcServerConfiguration.class,
            CanonicalGameplayAdmissionDecisionReadConfiguration.class)
        .withBean(SslBundles.class, () -> bundles)
        .withBean(
            io.micrometer.core.instrument.MeterRegistry.class,
            io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
        .withBean(
            RuntimeIdentity.class,
            () ->
                new RuntimeIdentity(
                    "game-session-service",
                    "discovery-listener-test",
                    "localhost",
                    Instant.EPOCH,
                    NAMESPACE,
                    NAMESPACE,
                    NAMESPACE))
        .withBean(ServiceEndpointsProperties.class, () -> endpoints)
        .withBean(CommonGrpcClientProperties.class, () -> serverClientTls)
        .withBean(GrpcChannelFactory.class, GrpcChannelFactory::new)
        .withBean(DSLContext.class, () -> mock(DSLContext.class))
        .withBean(CanonicalPlayerRouteReadService.class, () -> routes)
        .withBean(
            CanonicalPublishedPlayerRouteReadService.class,
            () -> mock(CanonicalPublishedPlayerRouteReadService.class))
        .withBean(
            CanonicalGameInstanceLaunchAssociationRepository.class,
            () -> mock(CanonicalGameInstanceLaunchAssociationRepository.class))
        .withPropertyValues(
            "spring.grpc.server.address=127.0.0.1:" + port,
            "spring.grpc.server.port=" + port,
            "spring.grpc.server.shutdown-grace-period=0s",
            "firemud.grpc.workload-namespace=" + NAMESPACE,
            "firemud.grpc.cert-chain=" + serverClientTls.getCertChain(),
            "firemud.grpc.private-key=" + serverClientTls.getPrivateKey(),
            "firemud.grpc.ca-cert=" + serverClientTls.getCaCert(),
            "firemud.grpc.plaintext=false",
            "firemud.auth.jwt-secret=test-only-game-session-discovery-secret",
            "firemud.canonical-gameplay-roster-owner-read.enabled=true",
            "firemud.canonical-game-instance-launch-association-owner-read.enabled=true")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(GrpcServerFactory.class))
              .isExactlyInstanceOf(BoundedGrpcServerFactory.class);
          var channel =
              new GrpcChannelFactory()
                  .buildChannelWithoutRetries("127.0.0.1:" + port, port, accountTls, false);
          try {
            var response =
                CanonicalGameplayAdmissionDecisionReadServiceGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(5, TimeUnit.SECONDS)
                    .listVisiblePublicProductionAdmissionTargets(
                        CanonicalGameplayAdmissionDecisionReadGrpcCodec.toDiscoveryRequest(
                            selector));
            assertThat(
                    CanonicalGameplayAdmissionDecisionReadGrpcCodec.fromDiscoveryResponse(
                            selector, response)
                        .targets())
                .isEmpty();
            verify(routes, times(2)).readVisiblePublicProductionTargets();
          } finally {
            channel.shutdownNow();
            assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
          }
        });
  }

  private static int loopbackPort() throws Exception {
    try (var socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static SslBundles serverBundles(LoopbackMtlsTestPki.Pki pki) throws Exception {
    var server = pki.identity(SERVER);
    var keys = KeyStore.getInstance("PKCS12");
    keys.load(null, null);
    keys.setKeyEntry(
        SERVER,
        server.privateKey(),
        TEST_KEY_PASSWORD.toCharArray(),
        new Certificate[] {server.certificate(), pki.caCertificate()});
    var trust = KeyStore.getInstance("PKCS12");
    trust.load(null, null);
    trust.setCertificateEntry("fixture-ca", pki.caCertificate());
    var bundles = new DefaultSslBundleRegistry();
    bundles.registerBundle(
        "firemud-grpc", SslBundle.of(SslStoreBundle.of(keys, TEST_KEY_PASSWORD, trust)));
    return bundles;
  }
}
