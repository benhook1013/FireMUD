package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionIncarnationSource.RegionScope;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionIncarnationSource.StableEvidence;
import org.junit.jupiter.api.Test;

class InstalledFixtureRegionIncarnationSourceTest {
  private static final String DIGEST = "a".repeat(64);

  @Test
  void carriesTheExactCanonicalCurrentQualification() throws Exception {
    var scope = scope();
    var original = evidence(scope);
    var parsed = InstalledFixtureRegionIncarnationSource.parse(original.canonicalBytes(), scope);
    assertThat(parsed).isEqualTo(original);
  }

  @Test
  void refusesACrossScopeOrAlteredQualification() {
    var scope = scope();
    var original = evidence(scope).canonicalBytes();
    assertThatThrownBy(() -> InstalledFixtureRegionIncarnationSource.parse(original, scope()))
        .isInstanceOf(IllegalArgumentException.class);
    var raw = new String(original, StandardCharsets.UTF_8);
    var noncanonical = (" " + raw).getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() -> InstalledFixtureRegionIncarnationSource.parse(noncanonical, scope))
        .isInstanceOf(IllegalArgumentException.class);
    var incomplete =
        raw.replace("\"noUnfinishedPriorWork\":true", "\"noUnfinishedPriorWork\":false")
            .getBytes(StandardCharsets.UTF_8);
    assertThatThrownBy(() -> InstalledFixtureRegionIncarnationSource.parse(incomplete, scope))
        .isInstanceOf(Exception.class);
  }

  private static RegionScope scope() {
    var tenant = UUID.randomUUID();
    var game = UUID.randomUUID();
    var region = UUID.randomUUID();
    return new RegionScope(
        tenant,
        game,
        region,
        CanonicalGameplayRegionRedisKeys.tenantRegionTag(tenant, game, region));
  }

  private static StableEvidence evidence(RegionScope scope) {
    var deployment =
        new ExpectedTargetDeploymentEvidence(
            "test-deployment",
            "test-generation",
            List.of("test-node"),
            "test-build",
            "test-registry",
            "sha256:" + DIGEST,
            "test-startup-state",
            "test-boot",
            "test-startup",
            "test-storage",
            "test-aof");
    return StableEvidence.fromCurrentSource(
        scope,
        "test-attestor",
        DIGEST,
        deployment,
        DIGEST,
        DIGEST,
        true,
        "test-non-reset",
        DIGEST,
        true,
        DIGEST,
        true,
        DIGEST);
  }
}
