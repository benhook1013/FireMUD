package net.firedevops.firemud.gamesession.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.gamesession.entity.GameplayAdmissionPointer;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerRepository;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class GameSessionJwtReadinessReceiverInstalledFixtureTest {
  private static final String ACCOUNT_URI = "spiffe://firemud/ns/dev/sa/account-service";
  private static final String GAME_SESSION_URI =
      RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN;
  private static final String RUN = "installed-run";
  private static final String PROJECT = "installed-project";
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private static LoopbackMtlsTestPki.Pki pki;

  @TempDir Path temp;
  private Path capability;
  private byte[] capabilityBytes;
  private Path caFile;
  private GameplayAdmissionPointerRepository pointers;
  private X509Certificate gameSessionLeaf;
  private X509Certificate accountLeaf;
  private String accountSpki;

  @BeforeAll
  static void createCertificates() throws Exception {
    pki =
        LoopbackMtlsTestPki.createInProcess(
            "installed readiness fixture",
            new IdentitySpec("game-session", GAME_SESSION_URI, true),
            new IdentitySpec("account", ACCOUNT_URI, false),
            new IdentitySpec("other-account", ACCOUNT_URI, false));
  }

  @BeforeEach
  void createFixture() throws Exception {
    caFile = temp.resolve("ca.crt");
    byte[] caCertificate = pki.caCertificate().getEncoded();
    Files.write(caFile, caCertificate);
    gameSessionLeaf = pki.identity("game-session").certificate();
    accountLeaf = pki.identity("account").certificate();
    accountSpki = digest(accountLeaf.getPublicKey().getEncoded());
    String caDigest = digest(caCertificate);
    String claimDigest = "1".repeat(64);
    String localDigest = digest(gameSessionLeaf.getEncoded());
    String operation =
        RunOwnedInitialAdmissionFixtureWireCodec.fixtureOperationId(
                claimDigest, RUN, PROJECT, localDigest, caDigest)
            .toString();
    capabilityBytes =
        """
        {
          "schema":"firemud.run-owned-initial-admission-fixture.v1",
          "runId":"%s",
          "composeProjectName":"%s",
          "operationId":"%s",
          "tenantId":867,
          "gameTemplateId":99,
          "ownerAccountId":88,
          "worldSlug":"demo",
          "worldDisplayName":"Demo World",
          "realmSlug":"production",
          "realmDisplayName":"Live Realm",
          "visible":true,
          "publicProductionRealm":true,
          "requiresCharacterSelection":false,
          "stateScope":"SHARED",
          "characterCreationPolicy":"PRESEEDED_ONLY",
          "gameSessionLeafSha256":"%s",
          "gameSessionUriSan":"%s",
          "caCertificateSha256":"%s",
          "worldManagementUriSan":"spiffe://firemud/ns/dev/sa/world-management-service",
          "worldManagementLeafSha256":"%s",
          "claimDigest":"%s"
        }
        """
            .replace("\n", "%n")
            .formatted(
                RUN,
                PROJECT,
                operation,
                localDigest,
                GAME_SESSION_URI,
                caDigest,
                "2".repeat(64),
                claimDigest)
            .getBytes(StandardCharsets.UTF_8);
    capability = temp.resolve("capability.json");
    writeImmutable(capability, capabilityBytes);
    pointers = mock(GameplayAdmissionPointerRepository.class);
  }

  @Test
  void exactTransportAndCurrentClosedFixtureAuthorizeOnlyTheExpectedAccount() throws Exception {
    var fixture =
        new GameSessionInstalledSignerReadiness(
            pointers, capability, digest(capabilityBytes), RUN, PROJECT, accountSpki, caFile);
    var expected = call(6565, accountLeaf, gameSessionLeaf);
    assertThat(fixture.permits(expected, new Metadata())).isTrue();
    assertThat(fixture.permits(call(6566, accountLeaf, gameSessionLeaf), new Metadata())).isFalse();
    assertThat(
            fixture.permits(
                call(6565, pki.identity("other-account").certificate(), gameSessionLeaf),
                new Metadata()))
        .isFalse();
    assertThat(fixture.permits(call(6565, gameSessionLeaf, gameSessionLeaf), new Metadata()))
        .isFalse();
    assertThat(fixture.permits(call(6565, accountLeaf, accountLeaf), new Metadata())).isFalse();
    var mixed = new Metadata();
    mixed.put(AUTHORIZATION, "Bearer credential");
    assertThat(fixture.permits(expected, mixed)).isFalse();
    var open = new GameplayAdmissionPointer();
    open.setGameInstanceId(7L);
    when(pointers.findByTenantIdAndWorldSlugAndRealmSlug(867L, "demo", "production"))
        .thenReturn(Optional.of(open));
    assertThat(fixture.permits(expected, new Metadata())).isFalse();
    assertThatThrownBy(fixture::requireCurrentClosedFixture)
        .isInstanceOf(IllegalStateException.class);
    when(pointers.findByTenantIdAndWorldSlugAndRealmSlug(867L, "demo", "production"))
        .thenReturn(Optional.empty());
    Files.delete(capability);
    writeImmutable(
        capability,
        (" " + new String(capabilityBytes, StandardCharsets.UTF_8))
            .getBytes(StandardCharsets.UTF_8));
    assertThat(fixture.permits(expected, new Metadata())).isFalse();
  }

  @Test
  void installedProfileAndOptInComposeWithExistingWorldAuthentication() throws Exception {
    var tls = new CommonGrpcClientProperties();
    tls.setCaCert(caFile.toString());
    tls.setCertChain(temp.resolve("game-session.pem").toString());
    tls.setPrivateKey(temp.resolve("game-session.key").toString());
    var runner =
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CommonSecurityAutoConfiguration.class))
            .withUserConfiguration(
                RunOwnedFixtureTerminalProofConfiguration.class,
                GameSessionInstalledSignerReadinessConfiguration.class)
            .withBean("jwtUtil", JwtUtil.class, () -> mock(JwtUtil.class))
            .withBean(
                CanonicalInitialAdmissionRepository.class,
                () -> mock(CanonicalInitialAdmissionRepository.class))
            .withBean(GameplayAdmissionPointerRepository.class, () -> pointers)
            .withBean(CommonGrpcClientProperties.class, () -> tls)
            .withBean(ServiceEndpointsProperties.class, ServiceEndpointsProperties::new)
            .withBean(GrpcChannelFactory.class, GrpcChannelFactory::new)
            .withBean(SslBundles.class, () -> mock(SslBundles.class))
            .withPropertyValues(
                "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true",
                "firemud.canonical-game-instance-launch-association-owner-read.enabled=true",
                "firemud.grpc.workload-namespace=dev",
                "spring.grpc.server.ssl.enabled=true",
                "spring.grpc.server.ssl.bundle=firemud-grpc",
                "spring.grpc.server.ssl.client-auth=REQUIRE",
                "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH=" + capability,
                "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_SHA256=" + digest(capabilityBytes),
                "FIREMUD_SMOKE_RUN_ID=" + RUN,
                "FIREMUD_SMOKE_COMPOSE_PROJECT_NAME=" + PROJECT,
                "FIREMUD_SMOKE_ACCOUNT_READINESS_LEAF_SPKI_SHA256=" + accountSpki);
    runner
        .withPropertyValues("spring.profiles.active=installed-play-kind")
        .run(context ->
            assertThat(context).doesNotHaveBean("gameSessionInstalledSignerReadinessReceiver"));
    var active = runner.withPropertyValues("FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED=true");
    active
        .withPropertyValues("spring.profiles.active=installed-play-kind,prod")
        .run(context ->
            assertThat(context).doesNotHaveBean("gameSessionInstalledSignerReadinessReceiver"));
    active
        .withPropertyValues("spring.profiles.active=installed-play-kind")
        .run(context -> {
          assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
          assertThat(context).hasBean("runOwnedFixtureTerminalProofReceiver");
          assertThat(context).hasBean("gameSessionInstalledSignerReadinessReceiver");
        });
  }

  private static ServerCall<?, ?> call(int port, X509Certificate peer, X509Certificate local)
      throws Exception {
    var session = mock(SSLSession.class);
    when(session.getPeerCertificates()).thenReturn(new Certificate[] {peer});
    when(session.getLocalCertificates()).thenReturn(new Certificate[] {local});
    var call = mock(ServerCall.class);
    when(call.getAttributes())
        .thenReturn(
            Attributes.newBuilder()
                .set(Grpc.TRANSPORT_ATTR_LOCAL_ADDR, new InetSocketAddress("127.0.0.1", port))
                .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session)
                .build());
    return call;
  }

  private static String digest(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static void writeImmutable(Path file, byte[] bytes) throws Exception {
    Files.write(file, bytes);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r--r--"));
  }
}
