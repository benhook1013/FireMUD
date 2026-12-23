package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.lettuce.core.RedisClient;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotEvidence;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec.ReadRequest;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAccountIssuerStateSource.ProtectedIssuerRedisSource;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerLayoutBootstrapRepository.TrustedLayoutDescriptor;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution;
import org.jooq.DSLContext;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Explicit issuer installation for the authenticated fixture while its owner holds are live. */
public final class RunOwnedIssuerBootstrap {
  private static final int MAX_SOURCE_BYTES = 16 * 1024;
  // A fixture observation brackets the Account read with two native owner rechecks.
  private static final Duration FIXTURE_OBSERVATION_BUDGET = Duration.ofSeconds(25);
  private static final String ISSUER = AccountIssuerSourceSnapshotEvidence.ISSUER_ID;
  private static final String LAYOUT_SCHEMA = "firemud.installed-issuer-layout/v1";
  private static final Set<String> LAYOUT_FIELDS =
      Set.of(
          "schema",
          "runId",
          "namespace",
          "issuerId",
          "capabilitySha256",
          "layoutVersion",
          "partitionCount",
          "partitionCapacity",
          "mappingIdentity");
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final DSLContext dsl;
  private final AccountIssuerAuthoritySourceClient account;
  private final Scope scope;
  private final QualifiedSources sources;
  private final ThreadLocal<HeldCoordination> heldPlay = new ThreadLocal<>();

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected DSL context owns the fixture issuer transaction configuration.")
  public RunOwnedIssuerBootstrap(
      DSLContext dsl,
      AccountIssuerAuthoritySourceClient account,
      Supplier<CoordinationPublisher> coordinationProvider,
      Path capabilityPath,
      String capabilityDigest,
      Path layoutPath,
      String layoutDigest,
      String namespace,
      String runId,
      String project) {
    this.dsl = Objects.requireNonNull(dsl);
    this.account = Objects.requireNonNull(account);
    this.scope = readScope(capabilityPath, capabilityDigest, namespace, runId, project);
    this.sources =
        new QualifiedSources(
            readAuthorizedLayout(layoutPath, layoutDigest, scope),
            Objects.requireNonNull(coordinationProvider));
  }

  /** Ensures the owner has installed initial issuer OPEN for the exact fixture request. */
  public QualifiedOpen ensureOpen() {
    var publisher = sources.coordinationProvider().get();
    if (publisher == null) throw unavailable();
    var layout = sources.layout();
    String layoutDigest = CanonicalGameplayIssuerMemberV2Codec.sha256(layout.exactBytes());
    var coordination = publisher.holdCoordination(scope, layoutDigest);
    if (coordination == null) throw unavailable();
    try (coordination) {
      var writer = coordination.writer();
      if (writer == null) throw unavailable();
      var request =
          new ReadRequest(scope.requestId(), scope.namespace(), scope.issuerId(), Optional.empty());
      var current =
          new CanonicalGameplayAccountIssuerStateSource(
              account, request, coordination, FIXTURE_OBSERVATION_BUDGET);
      var scripts =
          RedisScriptCatalog.fromContributions(
              List.of(new CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution()));
      var installed =
          CanonicalGameplayIssuerBootstrapCoverageOwner.installInitialOpenFromCurrentSources(
              dsl, writer, scripts, layout, current);
      return new QualifiedOpen(
          installed.anchor(), installed.control().liveBarrierEpoch().toString(), coordination);
    }
  }

  <T> T withCurrentIssuer(
      BiFunction<RedisClient, CanonicalGameplayAccountIssuerStateSource, T> operation) {
    var playScope = heldPlay.get();
    if (playScope != null) return apply(playScope, operation);
    try (var coordination = holdCoordination()) {
      return apply(coordination, operation);
    }
  }

  /**
   * Holds one issuer scope across a complete fixture PLAY on this thread. The installation owner
   * checks everything when the scope opens and closes, so the result is returned only after a
   * successful close.
   */
  <T> T holdIssuerDuringPlay(Supplier<T> play) {
    if (heldPlay.get() != null) throw unavailable();
    try (var coordination = holdCoordination()) {
      heldPlay.set(coordination);
      try {
        return play.get();
      } finally {
        heldPlay.remove();
      }
    }
  }

  private HeldCoordination holdCoordination() {
    var publisher = sources.coordinationProvider().get();
    if (publisher == null) throw unavailable();
    var coordination =
        publisher.holdCoordination(
            scope, CanonicalGameplayIssuerMemberV2Codec.sha256(sources.layout().exactBytes()));
    if (coordination == null) throw unavailable();
    return coordination;
  }

  private <T> T apply(
      HeldCoordination coordination,
      BiFunction<RedisClient, CanonicalGameplayAccountIssuerStateSource, T> operation) {
    var writer = coordination.writer();
    if (writer == null) throw unavailable();
    var request =
        new ReadRequest(scope.requestId(), scope.namespace(), scope.issuerId(), Optional.empty());
    return operation.apply(
        writer,
        new CanonicalGameplayAccountIssuerStateSource(
            account, request, coordination, FIXTURE_OBSERVATION_BUDGET));
  }

  /** Returned only after the original held scope has successfully closed. */
  public static final class QualifiedOpen {
    private final CanonicalGameplayIssuerInstalledAnchor anchor;
    private final String liveEpoch;
    private final HeldCoordination coordination;

    private QualifiedOpen(
        CanonicalGameplayIssuerInstalledAnchor anchor,
        String liveEpoch,
        HeldCoordination coordination) {
      this.anchor = anchor;
      this.liveEpoch = liveEpoch;
      this.coordination = coordination;
    }

    public void witness() {
      coordination.witnessCompletion(anchor, liveEpoch);
    }
  }

  private static Scope readScope(
      Path capabilityPath,
      String capabilityDigest,
      String namespace,
      String runId,
      String project) {
    if (!RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE.equals(namespace)) {
      throw unavailable();
    }
    var capability =
        RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(
            readPinned(capabilityPath, capabilityDigest));
    if (!capability.runId().equals(runId)
        || !capability.composeProjectName().equals(project)
        || !("spiffe://firemud/ns/" + namespace + "/sa/game-session-service")
            .equals(capability.gameSessionUriSan())) {
      throw unavailable();
    }
    UUID requestId =
        UUID.nameUUIDFromBytes(
            ("firemud:installed-issuer-bootstrap/v1:" + capabilityDigest)
                .getBytes(StandardCharsets.US_ASCII));
    return new Scope(runId, project, namespace, ISSUER, capabilityDigest, requestId);
  }

  private static TrustedLayoutDescriptor readAuthorizedLayout(
      Path path, String digest, Scope scope) {
    byte[] bytes = readPinned(path, digest);
    JsonNode layout;
    try {
      String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      layout = JSON.readTree(json);
    } catch (CharacterCodingException | JacksonException invalid) {
      throw unavailable();
    }
    if (layout == null
        || !layout.isObject()
        || layout.size() != LAYOUT_FIELDS.size()
        || !layout.propertyNames().containsAll(LAYOUT_FIELDS)
        || !LAYOUT_SCHEMA.equals(text(layout, "schema"))
        || !scope.runId().equals(text(layout, "runId"))
        || !scope.namespace().equals(text(layout, "namespace"))
        || !scope.issuerId().equals(text(layout, "issuerId"))
        || !scope.capabilityDigest().equals(text(layout, "capabilitySha256"))
        || !CanonicalGameplayIssuerLayoutBootstrapIntent.MAPPING_IDENTITY.equals(
            text(layout, "mappingIdentity"))) {
      throw unavailable();
    }
    return new TrustedLayoutDescriptor(
        scope.issuerId(),
        positiveInteger(layout, "layoutVersion"),
        positiveInteger(layout, "partitionCount"),
        positiveInteger(layout, "partitionCapacity"),
        CanonicalGameplayIssuerLayoutBootstrapIntent.MAPPING_IDENTITY,
        bytes);
  }

  private static byte[] readPinned(Path path, String digest) {
    if (digest == null || !digest.matches("[0-9a-f]{64}")) throw unavailable();
    byte[] bytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            path, MAX_SOURCE_BYTES, RunOwnedIssuerBootstrap::unavailable);
    if (!("sha256:" + digest).equals(CanonicalGameplayIssuerMemberV2Codec.sha256(bytes))) {
      throw unavailable();
    }
    return bytes;
  }

  private static String text(JsonNode record, String name) {
    JsonNode value = record.get(name);
    return value != null && value.isTextual() ? value.asString() : null;
  }

  private static BigInteger positiveInteger(JsonNode record, String name) {
    JsonNode value = record.get(name);
    if (value == null || !value.isIntegralNumber()) throw unavailable();
    BigInteger integer = value.bigIntegerValue();
    if (integer.signum() <= 0) throw unavailable();
    return integer;
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Verified run-owned issuer bootstrap inputs are required");
  }

  public record Scope(
      String runId,
      String project,
      String namespace,
      String issuerId,
      String capabilityDigest,
      UUID requestId) {}

  private record QualifiedSources(
      TrustedLayoutDescriptor layout, Supplier<CoordinationPublisher> coordinationProvider) {}

  /** Installed publisher of independently current Redis proof for the exact authorized layout. */
  @FunctionalInterface
  public interface CoordinationPublisher {
    HeldCoordination holdCoordination(Scope scope, String authorizedLayoutDigest);
  }

  /** Owns the same qualified Redis deployment during the physical issuer operation. */
  public interface HeldCoordination extends ProtectedIssuerRedisSource, AutoCloseable {
    PinnedRedisClient writer();

    default void witnessCompletion(
        CanonicalGameplayIssuerInstalledAnchor anchor, String liveEpoch) {
      throw unavailable();
    }

    @Override
    void close();
  }
}
