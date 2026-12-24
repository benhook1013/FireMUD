package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotEvidence;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient.HeldRecord;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerMemberV2Value.Incarnation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap.CoordinationPublisher;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap.HeldCoordination;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap.Scope;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads only the separate issuer lease from the disposable installation owner. */
public final class InstalledIssuerCoordinationPublisher implements CoordinationPublisher {
  private static final String SCHEMA = "firemud-kind-issuer-coordination-hold/v1";
  private static final int MAX_RECORD_BYTES = 16 * 1024;
  private static final int MAX_TEXT_LENGTH = 512;
  private static final int MAX_NODES = 32;
  private static final Set<String> RECORD_FIELDS =
      Set.of(
          "schema",
          "runId",
          "namespace",
          "issuerId",
          "capabilitySha256",
          "authorizedLayoutSha256",
          "attestorBinding",
          "acceptedAttestationDigest",
          "targetDeploymentEvidence",
          "coordOpsRoAclDigest",
          "coordRedisConfigObservedDigest");
  private static final Set<String> TARGET_FIELDS =
      Set.of(
          "deploymentIdentity",
          "deploymentGeneration",
          "canonicalNodeSet",
          "redisBuildIdentity",
          "luaScriptRegistryVersion",
          "luaScriptRegistryDigest",
          "startupState",
          "bootGeneration",
          "startupGeneration",
          "storageGeneration",
          "aofGeneration");
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final RunOwnedFixtureOwnerHoldClient owner;
  private final PinnedRedisClient writer;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The runtime owns the injected Redis writer and its pinned endpoint.")
  public InstalledIssuerCoordinationPublisher(Path issuerOwnerSocket, PinnedRedisClient writer) {
    // Closing a PLAY scope waits for complete checks of the issuer, region and Account owners.
    this.owner =
        RunOwnedFixtureOwnerHoldClient.withLatePin(
            issuerOwnerSocket, MAX_RECORD_BYTES, Duration.ofSeconds(30));
    this.writer = Objects.requireNonNull(writer);
  }

  @Override
  public HeldCoordination holdCoordination(Scope scope, String authorizedLayoutDigest) {
    if (scope == null
        || !validText(scope.runId())
        || !RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE.equals(
            scope.namespace())
        || !AccountIssuerSourceSnapshotEvidence.ISSUER_ID.equals(scope.issuerId())
        || scope.capabilityDigest() == null
        || !scope.capabilityDigest().matches("[0-9a-f]{64}")
        || authorizedLayoutDigest == null
        || !authorizedLayoutDigest.matches("sha256:[0-9a-f]{64}")) {
      throw unavailable();
    }
    try {
      var hold = owner.acquire();
      try {
        var incarnation =
            decode(hold.exactRecordBytes(), scope, authorizedLayoutDigest.substring(7));
        hold.requireCurrent();
        return new LiveHold(owner, hold, writer, scope, incarnation);
      } catch (IOException | RuntimeException invalid) {
        try (hold) {
          throw unavailable();
        }
      }
    } catch (IOException invalid) {
      throw unavailable();
    }
  }

  private static Incarnation decode(byte[] exactBytes, Scope scope, String layoutSha256)
      throws IOException {
    String json =
        StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(exactBytes)).toString();
    if (!Arrays.equals(exactBytes, Rfc8785CanonicalJson.canonicalizeStrictUtf8(json))) {
      throw unavailable();
    }
    JsonNode record = JSON.readTree(json);
    requireFields(record, RECORD_FIELDS);
    if (!SCHEMA.equals(text(record, "schema"))
        || !scope.runId().equals(text(record, "runId"))
        || !scope.namespace().equals(text(record, "namespace"))
        || !scope.issuerId().equals(text(record, "issuerId"))
        || !scope.capabilityDigest().equals(text(record, "capabilitySha256"))
        || !layoutSha256.equals(text(record, "authorizedLayoutSha256"))) {
      throw unavailable();
    }
    return new Incarnation(
        text(record, "attestorBinding"),
        text(record, "acceptedAttestationDigest"),
        target(record.get("targetDeploymentEvidence")),
        text(record, "coordOpsRoAclDigest"),
        text(record, "coordRedisConfigObservedDigest"));
  }

  private static ExpectedTargetDeploymentEvidence target(JsonNode evidence) {
    requireFields(evidence, TARGET_FIELDS);
    JsonNode nodes = evidence.get("canonicalNodeSet");
    if (!nodes.isArray() || nodes.isEmpty() || nodes.size() > MAX_NODES) throw unavailable();
    List<String> names = new ArrayList<>(nodes.size());
    for (JsonNode node : nodes) {
      if (!node.isTextual() || !validText(node.asString())) throw unavailable();
      names.add(node.asString());
    }
    return new ExpectedTargetDeploymentEvidence(
        text(evidence, "deploymentIdentity"),
        text(evidence, "deploymentGeneration"),
        names,
        text(evidence, "redisBuildIdentity"),
        text(evidence, "luaScriptRegistryVersion"),
        text(evidence, "luaScriptRegistryDigest"),
        text(evidence, "startupState"),
        text(evidence, "bootGeneration"),
        text(evidence, "startupGeneration"),
        text(evidence, "storageGeneration"),
        text(evidence, "aofGeneration"));
  }

  private static void requireFields(JsonNode object, Set<String> fields) {
    if (object == null
        || !object.isObject()
        || object.size() != fields.size()
        || !object.propertyNames().containsAll(fields)) {
      throw unavailable();
    }
  }

  private static String text(JsonNode object, String key) {
    JsonNode value = object.get(key);
    if (value == null || !value.isTextual() || !validText(value.asString())) throw unavailable();
    return value.asString();
  }

  private static boolean validText(String value) {
    return value != null
        && !value.isBlank()
        && value.length() <= MAX_TEXT_LENGTH
        && value.equals(value.strip())
        && value.chars().noneMatch(Character::isISOControl);
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Held installed issuer Coordination evidence is unavailable");
  }

  /** No definitive completion response was received from the exact fixture owner. */
  public static final class CompletionAcknowledgementUnavailable extends IllegalStateException {
    public CompletionAcknowledgementUnavailable() {
      super("Installed issuer completion acknowledgement is unavailable");
    }
  }

  static void requireCurrentWithin(HeldRecord hold, Deadline deadline) {
    long remaining = deadline.timeRemaining(TimeUnit.NANOSECONDS);
    if (remaining <= 0) throw unavailable();
    try {
      hold.requireCurrent(Duration.ofNanos(remaining));
    } catch (IOException invalid) {
      throw unavailable();
    }
    if (deadline.isExpired()) throw unavailable();
  }

  private record LiveHold(
      RunOwnedFixtureOwnerHoldClient owner,
      HeldRecord hold,
      PinnedRedisClient redisWriter,
      Scope scope,
      Incarnation incarnation)
      implements HeldCoordination {
    @Override
    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP",
        justification = "The issuer uses the runtime-owned writer only within this checked hold.")
    public PinnedRedisClient writer() {
      requireCurrent();
      return redisWriter;
    }

    @Override
    public Incarnation readCurrent(String issuer, Deadline deadline) {
      if (!scope.issuerId().equals(issuer) || deadline == null || deadline.isExpired()) {
        throw unavailable();
      }
      requireCurrentWithin(hold, deadline);
      return incarnation;
    }

    private void requireCurrent() {
      try {
        hold.requireCurrent();
      } catch (IOException invalid) {
        throw unavailable();
      }
    }

    @Override
    public void witnessCompletion(CanonicalGameplayIssuerInstalledAnchor anchor, String liveEpoch) {
      if (!scope.requestId().equals(anchor.bootstrapRequestId())
          || !scope.issuerId().equals(anchor.issuerId())) {
        throw unavailable();
      }
      final boolean acknowledged;
      try {
        acknowledged =
            owner.acknowledgeIssuerCompletion(
                String.join(
                    " ",
                    hold.confirmedCloseChallenge(),
                    anchor.bootstrapRequestId().toString(),
                    anchor.bootstrapOperationId().toString(),
                    liveEpoch,
                    anchor.exactAnchorDigest(),
                    anchor.layoutDescriptorDigest(),
                    anchor.incarnationDigest(),
                    anchor.partitionProofRootDigest(),
                    anchor.sourceCheckpointDigest(),
                    Objects.toString(anchor.sourceEventDigest(), "-")));
      } catch (IOException invalid) {
        throw new CompletionAcknowledgementUnavailable();
      }
      if (!acknowledged) throw unavailable();
    }

    @Override
    public void close() {
      try (hold) {
        hold.requireCurrent();
      } catch (IOException invalid) {
        throw unavailable();
      }
    }
  }
}
