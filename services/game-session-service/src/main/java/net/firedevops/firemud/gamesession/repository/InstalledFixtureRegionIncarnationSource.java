package net.firedevops.firemud.gamesession.repository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Reads the current first-region proof from the isolated installation owner. */
final class InstalledFixtureRegionIncarnationSource
    implements CanonicalGameplayRegionIncarnationSource {
  private static final int MAX_RECORD_BYTES = 65536;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final RunOwnedFixtureOwnerHoldClient owner;
  private final Path pin;

  InstalledFixtureRegionIncarnationSource(Path ownerSocket) {
    pin = ownerSocket.resolveSibling("expected-digest");
    owner =
        RunOwnedFixtureOwnerHoldClient.withLatePin(
            ownerSocket, MAX_RECORD_BYTES, Duration.ofSeconds(10));
  }

  /** Waits for the owner's complete region read, which must finish before a lease is requested. */
  void awaitPrepared(BooleanSupplier transportIsCurrent) {
    awaitOwnerRecord(pin.resolveSibling("prepared"), transportIsCurrent);
  }

  void awaitInitialProof(BooleanSupplier transportIsCurrent) {
    awaitOwnerRecord(pin, transportIsCurrent);
  }

  private static void awaitOwnerRecord(Path record, BooleanSupplier transportIsCurrent) {
    long start = System.nanoTime();
    while (!Files.exists(record, LinkOption.NOFOLLOW_LINKS)) {
      if (!transportIsCurrent.getAsBoolean()
          || System.nanoTime() - start >= Duration.ofSeconds(35).toNanos()) {
        throw new IllegalStateException(
            "Installed region incarnation proof did not become available");
      }
      try {
        Thread.sleep(Duration.ofMillis(50));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Installed region proof wait was interrupted");
      }
    }
  }

  @Override
  public StableEvidence readCurrent(RegionScope scope) {
    try (var held = owner.acquire()) {
      var current = parse(held.exactRecordBytes(), scope);
      held.requireCurrent();
      return current;
    } catch (IOException | RuntimeException unavailable) {
      throw new IllegalStateException("Installed region incarnation proof is unavailable");
    }
  }

  static StableEvidence parse(byte[] bytes, RegionScope expectedScope) throws IOException {
    if (bytes.length == 0 || bytes.length > MAX_RECORD_BYTES) {
      throw new IllegalArgumentException("Invalid installed region proof length");
    }
    var root = JSON.readTree(bytes);
    var scope = JSON.treeToValue(root.path("scope"), RegionScope.class);
    if (!expectedScope.equals(scope)) {
      throw new IllegalArgumentException("Installed region proof names another scope");
    }
    var current =
        new StableEvidence(
            scope,
            root.path("attestorBinding").asString(),
            root.path("acceptedAttestationDigest").asString(),
            JSON.treeToValue(
                root.path("targetDeploymentEvidence"), ExpectedTargetDeploymentEvidence.class),
            root.path("coordOpsRoAclDigest").asString(),
            root.path("coordRedisConfigObservedDigest").asString(),
            root.path("qualifiedNonResetProfile").asBoolean(),
            JSON.treeToValue(
                root.path("timelineInitializationQualification"),
                TimelineInitializationQualification.class));
    // Canonical re-encoding also checks the schema, required types and complete field set.
    if (!Arrays.equals(bytes, current.canonicalBytes())) {
      throw new IllegalArgumentException("Installed region proof is not canonical");
    }
    return current;
  }
}
