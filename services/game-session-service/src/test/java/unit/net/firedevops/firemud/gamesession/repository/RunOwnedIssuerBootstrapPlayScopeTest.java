package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.TreeMap;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotEvidence;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.Capability;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap.CoordinationPublisher;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap.HeldCoordination;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

@EnabledOnOs(OS.LINUX)
class RunOwnedIssuerBootstrapPlayScopeTest {
  private static final String RUN = "play-scope-run";
  private static final String DIGEST = "a".repeat(64);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @TempDir Path directory;
  private final CoordinationPublisher publisher = mock(CoordinationPublisher.class);
  private final HeldCoordination held = mock(HeldCoordination.class);
  private RunOwnedIssuerBootstrap issuers;

  @BeforeEach
  void installOwner() throws Exception {
    when(publisher.holdCoordination(any(), any())).thenReturn(held);
    when(held.writer()).thenReturn(mock(PinnedRedisClient.class));
    byte[] capability =
        JSON.writeValueAsBytes(
            new Capability(
                RunOwnedInitialAdmissionFixtureWireCodec.CAPABILITY_SCHEMA,
                RUN,
                RUN,
                RunOwnedInitialAdmissionFixtureWireCodec.fixtureOperationId(
                        DIGEST, RUN, RUN, DIGEST, DIGEST)
                    .toString(),
                1L,
                1L,
                1L,
                RunOwnedInitialAdmissionFixtureWireCodec.WORLD_SLUG,
                RunOwnedInitialAdmissionFixtureWireCodec.WORLD_DISPLAY_NAME,
                RunOwnedInitialAdmissionFixtureWireCodec.REALM_SLUG,
                RunOwnedInitialAdmissionFixtureWireCodec.REALM_DISPLAY_NAME,
                true,
                true,
                false,
                RunOwnedInitialAdmissionFixtureWireCodec.STATE_SCOPE,
                RunOwnedInitialAdmissionFixtureWireCodec.CHARACTER_CREATION_POLICY,
                DIGEST,
                RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN,
                DIGEST,
                RunOwnedInitialAdmissionFixtureWireCodec.WORLD_MANAGEMENT_URI_SAN,
                DIGEST,
                DIGEST));
    var layout = new TreeMap<String, Object>();
    layout.put("schema", "firemud.installed-issuer-layout/v1");
    layout.put("runId", RUN);
    layout.put("namespace", "dev");
    layout.put("issuerId", AccountIssuerSourceSnapshotEvidence.ISSUER_ID);
    layout.put("capabilitySha256", sha256(capability));
    layout.put("layoutVersion", BigInteger.ONE);
    layout.put("partitionCount", BigInteger.ONE);
    layout.put("partitionCapacity", BigInteger.valueOf(128));
    layout.put("mappingIdentity", CanonicalGameplayIssuerLayoutBootstrapIntent.MAPPING_IDENTITY);
    byte[] layoutBytes = JSON.writeValueAsString(layout).getBytes(StandardCharsets.UTF_8);
    issuers =
        new RunOwnedIssuerBootstrap(
            mock(DSLContext.class),
            mock(AccountIssuerAuthoritySourceClient.class),
            () -> publisher,
            readOnly("capability.json", capability),
            sha256(capability),
            readOnly("layout.json", layoutBytes),
            sha256(layoutBytes),
            "dev",
            RUN,
            RUN);
  }

  @Test
  void onePlayScopeServesEveryNestedIssuerOperationAndClosesOnce() {
    var result =
        issuers.holdIssuerDuringPlay(() -> {
          issuers.<String>withCurrentIssuer((redis, issuer) -> "candidate");
          verify(held, never()).close();
          return issuers.<String>withCurrentIssuer((redis, issuer) -> "admitted");
        });

    assertThat(result).isEqualTo("admitted");
    verify(publisher).holdCoordination(any(), any());
    verify(held).close();
    issuers.<String>withCurrentIssuer((redis, issuer) -> "later");
    verify(publisher, times(2)).holdCoordination(any(), any());
  }

  @Test
  void aFailedClosingCheckRefusesACompletedPlay() {
    doThrow(new IllegalStateException("closing check")).doNothing().when(held).close();

    assertThatThrownBy(() -> issuers.holdIssuerDuringPlay(() -> "admitted"))
        .hasMessage("closing check");
    assertThat(issuers.holdIssuerDuringPlay(() -> "retry")).isEqualTo("retry");
    verify(publisher, times(2)).holdCoordination(any(), any());
    verify(held, times(2)).close();
  }

  @Test
  void aFailedPlayStillClosesItsScopeAndReleasesTheThread() {
    var failure = new IllegalStateException("play");

    assertThatThrownBy(() ->
            issuers.holdIssuerDuringPlay(() -> {
              throw failure;
            }))
        .isSameAs(failure);
    verify(held).close();
    assertThat(issuers.holdIssuerDuringPlay(() -> "retry")).isEqualTo("retry");
    verify(publisher, times(2)).holdCoordination(any(), any());
    verify(held, times(2)).close();
  }

  private Path readOnly(String name, byte[] bytes) throws Exception {
    var file = Files.write(directory.resolve(name), bytes);
    return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
  }

  private static String sha256(byte[] bytes) {
    return CanonicalGameplayIssuerMemberV2Codec.sha256(bytes).substring("sha256:".length());
  }
}
